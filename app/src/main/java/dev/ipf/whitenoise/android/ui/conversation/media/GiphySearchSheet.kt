@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.GIPHY_QUERY_MAX_LENGTH
import dev.ipf.whitenoise.android.media.GiphySearchClient
import dev.ipf.whitenoise.android.media.GiphySearchPage
import dev.ipf.whitenoise.android.media.GiphySearchResult
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyVerticalGrid
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.delay

private const val PREVIEW_VISIBLE_FRACTION = 0.05f
private const val SHEET_HEIGHT_SHARE = 0.82f
private const val RESULT_TILE_ASPECT_RATIO = 1.25f
private val ResultTileMinWidth = 132.dp
private val PreviewIndicatorSize = 24.dp

/** Presents debounced GIPHY search, opt-in trending, and bounded pagination. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GiphySearchSheet(
    apiKey: String,
    onDismiss: () -> Unit,
    onSend: (String) -> Unit,
) {
    val client = remember(apiKey) { GiphySearchClient(apiKey) }
    val loader = remember { GiphyPreviewLoader.shared() }
    val configuration = LocalConfiguration.current
    val language = ConfigurationCompat.getLocales(configuration)[0]?.language.orEmpty()
    val searchField = remember { TextFieldState() }
    val query = searchField.text.toString().trim()
    var browsingTrending by remember { mutableStateOf(false) }
    LaunchedEffect(query) {
        if (query.isNotEmpty()) browsingTrending = false
    }
    val source =
        when {
            query.isNotEmpty() -> GiphyFeedSource.Search(query)
            browsingTrending -> GiphyFeedSource.Trending
            else -> GiphyFeedSource.Idle
        }
    var retryAttempt by remember(source) { mutableIntStateOf(0) }
    val fetchPage: suspend (GiphyFeedSource, Int) -> GiphySearchPage? =
        remember(client, language) {
            { target, offset ->
                when (target) {
                    GiphyFeedSource.Idle -> null
                    GiphyFeedSource.Trending -> client.trendingPage(offset)
                    is GiphyFeedSource.Search -> client.searchPage(target.query, language, offset)
                }
            }
        }
    val feed = rememberGiphyPagedFeed(source, retryAttempt, fetchPage)

    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss) {
        WhiteNoiseSheetHeader(stringResource(R.string.giphy_search_title), onClose = onDismiss)
        GiphySearchContent(
            searchField = searchField,
            state = feed.state,
            onRetry = { retryAttempt++ },
            onBrowseTrending = { browsingTrending = true },
            onLoadMore = feed::loadMore,
            onSend = { result ->
                val currentQuery = searchField.text.toString().trim()
                val matchesSource =
                    when (source) {
                        GiphyFeedSource.Idle -> false
                        GiphyFeedSource.Trending -> currentQuery.isEmpty() && browsingTrending
                        is GiphyFeedSource.Search -> currentQuery == source.query
                    }
                if (matchesSource) onSend(result.media.wireText())
            },
            preview = { result, active -> rememberGiphySearchPreview(result, loader, active) },
            modifier = Modifier.heightIn(max = configuration.screenHeightDp.dp * SHEET_HEIGHT_SHARE),
        )
    }
}

internal sealed interface GiphyPreviewState {
    data object Loading : GiphyPreviewState

    data object Unavailable : GiphyPreviewState

    data class Playable(
        val preview: GiphyPreview,
    ) : GiphyPreviewState
}

/** Renders the disclosure, search field, results, and pagination footer in one scrollable area. */
@Suppress("LongParameterList") // State, actions and reusable preview slot are independent.
@Composable
internal fun GiphySearchContent(
    searchField: TextFieldState,
    state: GiphySearchState,
    onRetry: () -> Unit,
    onSend: (GiphySearchResult) -> Unit,
    preview: @Composable (GiphySearchResult, Boolean) -> GiphyPreviewState,
    modifier: Modifier = Modifier,
    onBrowseTrending: () -> Unit = {},
    onLoadMore: () -> Unit = {},
) {
    val motionEnabled = rememberSystemAnimationsEnabled()
    WhiteNoiseLazyVerticalGrid(
        columns = GridCells.Adaptive(ResultTileMinWidth),
        modifier = modifier.fillMaxWidth(),
        contentPadding =
            PaddingValues(
                horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                vertical = WhiteNoiseSpacing.Related,
            ),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            GiphySearchControls(searchField)
        }
        val resultsState = state as? GiphySearchState.Results
        val results = resultsState?.items.orEmpty()
        val hasFooter =
            resultsState != null &&
                (resultsState.hasMore || resultsState.loadingMore || resultsState.loadMoreFailed)
        if (results.isEmpty() && !hasFooter) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                GiphySearchStatus(state, onRetry, onBrowseTrending)
            }
        }
        items(results, key = { it.media.url }) { result ->
            var visible by remember { mutableStateOf(false) }
            val active = visible && giphyTilesInUse()
            GiphySearchTile(
                result = result,
                preview = preview(result, active),
                motionEnabled = motionEnabled,
                playing = active,
                showSpinner = visible,
                modifier = Modifier.onVisibilityChanged(minFractionVisible = PREVIEW_VISIBLE_FRACTION) { visible = it },
                onSend = { onSend(result) },
            )
        }
        if (hasFooter) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                GiphyLoadMoreFooter(checkNotNull(resultsState), onLoadMore)
            }
        }
    }
}

/** Places the provider disclosure above the field before typing or tapping trending can trigger a request. */
@Composable
private fun GiphySearchControls(searchField: TextFieldState) {
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        Text(
            stringResource(R.string.giphy_search_privacy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val credit = stringResource(R.string.giphy_search_powered_by)
        Row(
            modifier = Modifier.clearAndSetSemantics { contentDescription = credit },
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.giphy_search_powered_by_prefix),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Image(
                painter = painterResource(R.drawable.giphy_logo),
                contentDescription = null,
                modifier =
                    Modifier
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(Color.Black)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .width(80.dp),
            )
        }
        val label = stringResource(R.string.giphy_search_hint)
        WhiteNoiseTextField(
            state = searchField,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            trailingIcon =
                if (searchField.text.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { searchField.clearText() },
                            modifier = Modifier.testTag("giphy.search.clear"),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.giphy_clear_search),
                            )
                        }
                    }
                } else {
                    null
                },
            inputTransformation = InputTransformation.maxLengthReject(GIPHY_QUERY_MAX_LENGTH),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            lineLimits = TextFieldLineLimits.SingleLine,
        )
    }
}

/** Keeps idle opt-in trending, loading, empty results, and request failure readable and actionable. */
@Composable
private fun GiphySearchStatus(
    state: GiphySearchState,
    onRetry: () -> Unit,
    onBrowseTrending: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().padding(vertical = WhiteNoiseSpacing.Related),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            GiphySearchState.Idle ->
                OutlinedButton(
                    onClick = onBrowseTrending,
                    modifier = Modifier.testTag("giphy.browse_trending"),
                ) {
                    Text(stringResource(R.string.giphy_browse_trending))
                }
            GiphySearchState.Loading -> CircularProgressIndicator()
            GiphySearchState.Failed ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.giphy_search_failed))
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                }
            is GiphySearchState.Results -> Text(stringResource(R.string.giphy_search_empty))
        }
    }
}

/** Shows bounded pagination controls below loaded results without hiding existing tiles on failure. */
@Composable
private fun GiphyLoadMoreFooter(
    state: GiphySearchState.Results,
    onLoadMore: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().padding(vertical = WhiteNoiseSpacing.Related),
        contentAlignment = Alignment.Center,
    ) {
        when {
            state.loadingMore -> CircularProgressIndicator(Modifier.size(PreviewIndicatorSize))
            state.loadMoreFailed ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.giphy_load_more_failed), textAlign = TextAlign.Center)
                    TextButton(
                        onClick = onLoadMore,
                        modifier = Modifier.testTag("giphy.load_more.retry"),
                    ) { Text(stringResource(R.string.retry)) }
                }
            state.hasMore ->
                OutlinedButton(
                    onClick = onLoadMore,
                    modifier = Modifier.testTag("giphy.load_more"),
                ) { Text(stringResource(R.string.giphy_load_more)) }
        }
    }
}

/** A result becomes actionable only after its preview has shown that the GIF moves. */
@Composable
private fun GiphySearchTile(
    result: GiphySearchResult,
    preview: GiphyPreviewState,
    motionEnabled: Boolean,
    playing: Boolean,
    showSpinner: Boolean,
    modifier: Modifier,
    onSend: () -> Unit,
) {
    val title = result.title ?: stringResource(R.string.gif)
    val selectionEnabled = preview is GiphyPreviewState.Playable
    Box(
        modifier
            .aspectRatio(RESULT_TILE_ASPECT_RATIO)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(
                enabled = selectionEnabled,
                onClickLabel = stringResource(R.string.giphy_send_result, title),
                role = Role.Button,
                onClick = { if (selectionEnabled) onSend() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        when (preview) {
            is GiphyPreviewState.Playable -> GiphyPreviewImage(preview.preview, title, motionEnabled, playing)
            else ->
                GiphyPreviewPlaceholder(
                    title,
                    loading = preview == GiphyPreviewState.Loading,
                    showSpinner = showSpinner,
                )
        }
    }
}

/** Keeps loading and unavailable previews readable while their send action is disabled. */
@Composable
private fun GiphyPreviewPlaceholder(
    title: String,
    loading: Boolean,
    showSpinner: Boolean = true,
) {
    Column(
        modifier = Modifier.padding(WhiteNoiseSpacing.Related),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        if (loading && showSpinner) {
            CircularProgressIndicator(Modifier.size(PreviewIndicatorSize))
        }
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        val status = if (loading) R.string.giphy_preview_loading else R.string.giphy_preview_unavailable
        Text(stringResource(status), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
}

/** Loops already-decoded pixels while [playing], keeps the frame it stopped at, and honors the motion preference. */
@Composable
private fun GiphyPreviewImage(
    preview: GiphyPreview,
    title: String,
    motionEnabled: Boolean,
    playing: Boolean,
) {
    var index by remember(preview, motionEnabled) { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(preview, motionEnabled, playing, lifecycle) {
        if (!motionEnabled || !playing) return@LaunchedEffect
        // A stopped app composes no more frames, so [playing] can stay true there and must not keep the timer running.
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(preview.frames[index].durationMs)
                index = (index + 1) % preview.frames.size
            }
        }
    }
    Image(preview.frames[index].image, title, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
}

/** Whether the app is in front with a focused window, the condition for recording and playing any tile. */
@Composable
private fun giphyTilesInUse(): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow
        .collectAsState()
    return lifecycle.isAtLeast(Lifecycle.State.RESUMED) && LocalWindowInfo.current.isWindowFocused
}

/** Shows the tile's recent preview at once and retires its recording when it is no longer [active] or its result. */
@Composable
private fun rememberGiphySearchPreview(
    result: GiphySearchResult,
    loader: GiphyPreviewLoader,
    active: Boolean,
): GiphyPreviewState {
    val state =
        remember(result.previewMedia, active) {
            val recent = loader.recent(result.previewMedia)
            mutableStateOf(recent?.let { GiphyPreviewState.Playable(it) } ?: GiphyPreviewState.Loading)
        }
    LaunchedEffect(state) {
        if (active) {
            loader.load(result.previewMedia) { preview ->
                state.value = preview?.let { GiphyPreviewState.Playable(it) } ?: GiphyPreviewState.Unavailable
            }
        }
    }
    return state.value
}
