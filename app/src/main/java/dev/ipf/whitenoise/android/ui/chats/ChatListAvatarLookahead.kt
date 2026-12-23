package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.DisplayAvatarGeneration
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatRowAvatarWindow
import dev.ipf.whitenoise.android.state.FIRST_FRAME_DURABLE_AVATAR_ROWS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.backfillChatListDisplayAvatars
import dev.ipf.whitenoise.android.state.keepChatRowAvatarsResident
import dev.ipf.whitenoise.android.state.prepareFolderDisplayAvatars
import dev.ipf.whitenoise.android.ui.common.LocalAvatarLoadsAllowed
import dev.ipf.whitenoise.android.ui.common.LocalChatRowAvatarEdgePx
import dev.ipf.whitenoise.android.ui.common.RetainedGroupAvatarPreparation
import dev.ipf.whitenoise.android.ui.conversation.messageDayLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Locale

private const val AVATAR_ROWS_AHEAD = 32
private const val AVATAR_ROWS_BEHIND = 12
private const val IDLE_AVATAR_START_MS = 400L

/** Prepares avatars near the visible rows, and the first chat's day label, before the reader reaches them. */
@Composable
internal fun WhiteNoiseAppState.observeChatListAvatarLookahead(
    rows: List<ChatListItem>,
    listState: LazyListState,
    rowKey: (ChatListItem) -> String,
    accountRef: String?,
    preparation: RetainedGroupAvatarPreparation?,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentRows by rememberUpdatedState(rows)
    val rowIndices = remember(rows, rowKey) { rows.withIndex().associate { (index, row) -> rowKey(row) to index } }
    val indicesByKey by rememberUpdatedState(rowIndices)
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val runtime = runtimeGeneration
    val edgePx = with(LocalDensity.current) { CHAT_ROW_AVATAR_SIZE.roundToPx() }
    LaunchedEffect(listState) { prepareFirstChatDayLabel(listState) }
    LaunchedEffect(this, runtime, accountRef, listState, lifetime, lifecycle, preparation, edgePx) {
        val account = accountRef ?: return@LaunchedEffect
        val retained = preparation?.pixels?.takeIf { it.matchesOwner(account, runtime, lifetime) }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val attempted = mutableMapOf<DisplayAvatarKey, DisplayAvatarGeneration>()
            val residency = MutableStateFlow<ChatRowAvatarWindow<ChatListItem>?>(null)
            val owns = {
                activeAccountRef == account &&
                    runtimeGeneration == runtime &&
                    AvatarImageLoader.currentCacheLifetime() == lifetime
            }
            launch(Dispatchers.Default) { keepChatRowAvatarsResident(account, edgePx, residency, owns) }
            snapshotFlow {
                val visible =
                    listState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                        (info.key as? String)?.let(indicesByKey::get)
                    }
                AvatarLookaheadWindow(
                    currentRows,
                    visible.minOrNull() ?: -1,
                    visible.maxOrNull() ?: -1,
                    listState.isScrollInProgress,
                    listState.lastScrolledForward,
                )
            }.collectLatest { window ->
                if (window.first < 0 || activeAccountRef != account) return@collectLatest
                residency.value = ChatRowAvatarWindow(window.rows, window.first, window.last, window.forward)
                if (!window.scrolling) {
                    delay(IDLE_AVATAR_START_MS)
                    val generation = displayAvatars.generation(account)
                    val nearby = avatarLookaheadIndices(window.first, window.last, window.rows.size, window.forward)
                    backfillChatListDisplayAvatars(generation, nearby.map(window.rows::get), attempted, retained, owns)
                }
            }
        }
    }
}

/**
 * Builds the platform's day-label formatter in the background once [listState] shows chats, so the first chat opened
 * does not build it in its opening frame. The platform keeps it for the current language.
 */
internal suspend fun prepareFirstChatDayLabel(
    listState: LazyListState,
    prepare: () -> Unit = { messageDayLabel(Instant.now().epochSecond.toULong(), Locale.getDefault()) },
) {
    snapshotFlow { listState.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
    withContext(Dispatchers.Default) { prepare() }
}

private data class AvatarLookaheadWindow(
    val rows: List<ChatListItem>,
    val first: Int,
    val last: Int,
    val scrolling: Boolean,
    val forward: Boolean,
)

internal fun avatarLookaheadIndices(
    first: Int,
    last: Int,
    rowCount: Int,
    forward: Boolean,
): List<Int> {
    val before = if (forward) AVATAR_ROWS_BEHIND else AVATAR_ROWS_AHEAD
    val after = if (forward) AVATAR_ROWS_AHEAD else AVATAR_ROWS_BEHIND
    val backward = first - 1 downTo (first - before).coerceAtLeast(0)
    val forwardRows = last + 1 until (last + 1 + after).coerceAtMost(rowCount)
    return if (forward) forwardRows + backward else backward + forwardRows
}

/**
 * Selects the tapped folder synchronously while prewarming its avatars asynchronously.
 * New chip taps supersede pending prewarm work, and leaving the account or closing the chip row cancels it.
 */
@Composable
internal fun rememberChatFolderAvatarSelection(
    appState: WhiteNoiseAppState,
    accountRef: String,
    select: (String?) -> Unit,
    candidates: (String?) -> List<ChatListItem>,
): (String?) -> Unit {
    val scope = rememberCoroutineScope()
    val handoff = remember { FolderAvatarHandoff() }
    val currentSelect by rememberUpdatedState(select)
    val currentCandidates by rememberUpdatedState(candidates)
    return remember(appState, accountRef, scope, handoff) {
        { id ->
            handoff.job?.cancel()
            if (appState.activeAccountRef == accountRef) currentSelect(id)
            handoff.job =
                scope.launch {
                    if (appState.activeAccountRef == accountRef) {
                        appState.prepareFolderDisplayAvatars(accountRef, currentCandidates(id))
                    }
                }
        }
    }
}

private class FolderAvatarHandoff {
    var job: Job? = null
}

/** Compose can keep a shared key or fall back to the prior index when its key map misses. */
internal fun folderAvatarViewport(
    rows: List<ChatListItem>,
    viewport: LazyListState?,
): List<ChatListItem> {
    if (viewport == null) return rows
    val layout = viewport.layoutInfo.visibleItemsInfo
    val previous = viewport.firstVisibleItemIndex
    val anchor = layout.firstOrNull { it.index == previous }?.key
    val keyed = rows.indexOfFirst { it.id == anchor }.takeIf { it >= 0 }
    val lastStart = (rows.size - layout.size).coerceAtLeast(0)
    val starts = listOfNotNull(keyed, previous).map { it.coerceAtMost(lastStart) }.distinct()
    val rowsPerStart = FIRST_FRAME_DURABLE_AVATAR_ROWS / starts.size
    return starts.flatMap { rows.subList(it, minOf(it + rowsPerStart, rows.size)) }.distinctBy(ChatListItem::id)
}

private val CHAT_LIST_COMPOSITION_AHEAD = 900.dp
private val CHAT_LIST_COMPOSITION_BEHIND = 450.dp
private const val CHAT_LIST_ROW_CONTENT_TYPE = "chat-row"

/** Let Compose reuse measured row slots near the viewport, starting on scroll. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberChatAvatarListState(): LazyListState =
    rememberLazyListState(
        cacheWindow =
            remember {
                LazyLayoutCacheWindow(
                    ahead = CHAT_LIST_COMPOSITION_AHEAD,
                    behind = CHAT_LIST_COMPOSITION_BEHIND,
                    isNonScrollCachingEnabled = false,
                )
            },
    )

@Composable
internal fun rememberChatAvatarVisibleKeys(listState: LazyListState): State<Set<Any>> =
    remember(listState) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key } }
    }

/** One lazy-list interval per section, with the existing stable keys and full-list motion indices. */
internal fun LazyListScope.chatListRows(
    rows: List<ChatListItem>,
    key: (ChatListItem) -> String,
    visibleKeys: State<Set<Any>>,
    indexOffset: Int = 0,
    content: @Composable LazyItemScope.(ChatListItem, Int) -> Unit,
) {
    itemsIndexed(
        rows,
        key = { _, row -> key(row) },
        contentType = { _, _ -> CHAT_LIST_ROW_CONTENT_TYPE },
    ) { index, row ->
        val rowKey = key(row)
        val visible = remember(visibleKeys, rowKey) { derivedStateOf { rowKey in visibleKeys.value } }
        val rowEdgePx = with(LocalDensity.current) { CHAT_ROW_AVATAR_SIZE.roundToPx() }
        CompositionLocalProvider(
            LocalAvatarLoadsAllowed provides visible.value,
            LocalChatRowAvatarEdgePx provides rowEdgePx,
        ) {
            content(row, indexOffset + index)
        }
    }
}

internal fun LazyListScope.chatListRowsWithPinnedBoundary(
    rows: List<ChatListItem>,
    pinnedBoundary: Int?,
    placementDurationMillis: Int,
    visibleKeys: State<Set<Any>>,
    content: @Composable LazyItemScope.(ChatListItem, Int) -> Unit,
) {
    val boundary = pinnedBoundary?.takeIf { it in rows.indices }
    if (boundary == null) {
        chatListRows(rows, ChatListItem::id, visibleKeys, content = content)
        return
    }
    chatListRows(rows.subList(0, boundary), ChatListItem::id, visibleKeys, content = content)
    chatListPinnedBoundaryItem(placementDurationMillis)
    chatListRows(rows.subList(boundary, rows.size), ChatListItem::id, visibleKeys, boundary, content)
}
