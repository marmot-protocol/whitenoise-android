package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalScaffoldBodyInputBlocked
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import kotlinx.coroutines.CompletableDeferred
import kotlin.math.roundToInt

/** Four per-chat destinations backed by the chat's retained local history. */
internal enum class SharedContentCategory(
    val titleRes: Int,
) {
    Media(R.string.shared_content_photos_videos),
    Links(R.string.global_search_content_links),
    Documents(R.string.media_type_documents),
    Voice(R.string.shared_media_tab_voice),
}

/** Filters preserve native newest-first source identity and never initiate network or history requests. */
internal enum class SharedVisualFilter(
    val titleRes: Int,
) {
    All(R.string.chat_list_filter_all),
    Images(R.string.shared_media_tab_images),
    Videos(R.string.shared_media_tab_videos),
}

/** Visual tiles matching the filter. */
internal fun SharedMediaTiles.visualsFor(filter: SharedVisualFilter): List<SharedMediaTile> =
    when (filter) {
        SharedVisualFilter.All -> visuals
        SharedVisualFilter.Images -> images
        SharedVisualFilter.Videos -> videos
    }

/** Whether [category] has content or the Links read needs another attempt. */
internal fun SharedMediaTiles.hasShared(
    category: SharedContentCategory,
    history: Set<AttachmentCategoryFfi>?,
): Boolean {
    val indexed = history.orEmpty()
    return when (category) {
        SharedContentCategory.Media ->
            visuals.isNotEmpty() || AttachmentCategoryFfi.IMAGE in indexed || AttachmentCategoryFfi.VIDEO in indexed
        SharedContentCategory.Links -> urls.isNotEmpty() || linkStatus?.retry != null
        SharedContentCategory.Documents -> files.isNotEmpty() || AttachmentCategoryFfi.FILE in indexed
        SharedContentCategory.Voice -> voice.isNotEmpty() || AttachmentCategoryFfi.AUDIO in indexed
    }
}

/** Image/video chips only help when the chat holds both; with one kind, All already is that kind. */
internal fun SharedMediaTiles.offersVisualFilters(history: Set<AttachmentCategoryFfi>?): Boolean {
    val indexed = history.orEmpty()
    return (images.isNotEmpty() || AttachmentCategoryFfi.IMAGE in indexed) &&
        (videos.isNotEmpty() || AttachmentCategoryFfi.VIDEO in indexed)
}

/** Optional peer-category tab strip supplied by [SharedContentDestination] when multiple categories exist. */
private val LocalSharedContentCategoryBar = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** Optional title override so a multi-category view uses "Shared in chat" rather than one tab's title. */
private val LocalSharedContentTitle = staticCompositionLocalOf<String?> { null }

/** Populated shared-content categories for this chat, in display order. */
internal fun SharedMediaTiles.sharedCategories(history: Set<AttachmentCategoryFfi>?): List<SharedContentCategory> =
    SharedContentCategory.entries.filter { hasShared(it, history) }

private const val SHARED_ROW_ENTER_MILLIS = 160

/** First available destination and its one-time entrance on the current overview. */
internal class SharedContentHub(
    val category: SharedContentCategory,
    private val entrance: Animatable<Float, AnimationVector1D>?,
) {
    /** Measure the full label and icon before starting the clock, even on a slow first composition. */
    @Composable
    fun rowModifier(): Modifier {
        if (entrance == null) return Modifier
        val measured = remember(entrance) { CompletableDeferred<Unit>() }
        LaunchedEffect(entrance) {
            measured.await()
            entrance.animateTo(1f, tween(SHARED_ROW_ENTER_MILLIS))
        }
        return Modifier
            .graphicsLayer {
                clip = true
                alpha = entrance.value
            }.layout { measurable, constraints ->
                val row = measurable.measure(constraints)
                val height = constraints.constrainHeight((row.height * entrance.value).roundToInt())
                layout(row.width, height) {
                    if (height > 0) row.placeRelative(0, 0)
                }
            }.onSizeChanged { if (it.height > 0) measured.complete(Unit) }
    }
}

/**
 * The overview must observe the empty state before the optional row exists. A prepopulated
 * overview, a returning child route and a page still opening all need their full height at once.
 *
 * Older links are searched only once no attachment offers the row. When the last attachment goes, the row stays until
 * the attachments and tiles are known and that search has settled, so a chat with links does not lose it for a moment.
 */
@Composable
internal fun rememberSharedContentHub(
    owner: Any,
    tiles: SharedMediaTiles,
    history: Set<AttachmentCategoryFfi>?,
): SharedContentHub? {
    val categories = tiles.sharedCategories(history)
    // Let the attachment probe settle before using the Links retry as the only destination.
    val category =
        categories.firstOrNull { it != SharedContentCategory.Links || tiles.urls.isNotEmpty() }
            ?: categories.firstOrNull().takeIf { history != null }
    val offered = remember(owner) { OfferedShared() }
    val pending = history == null || tiles.isLoading || tiles.linkStatus?.loading == true
    val shown = category ?: SharedContentCategory.Links.takeIf { offered.now && pending }
    SideEffect { offered.now = shown != null }
    var presented by remember(owner) { mutableStateOf(shown != null) }
    if (shown == null) return null

    val motion = rememberSystemAnimationsEnabled()
    val bodyBlocked = LocalScaffoldBodyInputBlocked.current
    val morph = LocalSettingsCardMorph.current
    val entrance =
        remember(owner, motion) {
            val settled = presented || !motion || bodyBlocked?.value == true || morph?.animating == true
            if (settled) null else Animatable(0f)
        }
    // A rebind or change of the leading category must not replay the entrance.
    SideEffect { presented = true }
    return SharedContentHub(shown, entrance)
}

/** Whether the last composition offered the Shared row. Only the next one reads it, so it is not snapshot state. */
private class OfferedShared {
    var now = false
}

/** Single 1-line hub row for chat details linking to the shared-content tabs. */
internal fun SettingsGroupScope.sharedContentHubRow(
    hub: SharedContentHub?,
    onOpen: (SharedContentCategory) -> Unit,
) {
    if (hub == null) return
    row("shared_content") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.shared_content_in_chat),
            routeKey = "shared-content",
            onClick = { onOpen(hub.category) },
            modifier = hub.rowModifier().testTag("chat_info.shared_media"),
            leading = { SettingsLeadingIcon(R.drawable.ic_imagesmode) },
        )
    }
}

/**
 * Full-screen shared-content destination that opens directly to [selectedCategory] and renders a tab strip
 * across all populated categories when more than one exists.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun SharedContentDestination(
    tiles: SharedMediaTiles,
    history: Set<AttachmentCategoryFfi>?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    selectedCategory: SharedContentCategory,
    onSelectCategory: (SharedContentCategory) -> Unit,
    onBack: () -> Unit,
    onJumpToMessage: (String) -> Unit,
) {
    val categories =
        SharedContentCategory.entries.filter {
            tiles.hasShared(it, history) ||
                (it == SharedContentCategory.Links && selectedCategory == it && tiles.linkStatus?.loading == true)
        }
    val active = if (selectedCategory in categories) selectedCategory else categories.firstOrNull() ?: selectedCategory
    // A fallback to Links also opens its history without changing the requested tab.
    SideEffect { if (active == SharedContentCategory.Links) tiles.linkStatus?.onOpen?.invoke() }
    DisposableEffect(appState, active) {
        onDispose { appState.attachmentOpens.retireRetryActions() }
    }
    val title = if (categories.size > 1) stringResource(R.string.shared_content_in_chat) else null
    val tabBar: (@Composable () -> Unit)? =
        if (categories.size > 1) {
            {
                SharedContentCategoryTabs(
                    categories = categories,
                    selected = active,
                    onSelect = onSelectCategory,
                )
            }
        } else {
            null
        }
    CompositionLocalProvider(
        LocalSharedContentTitle provides title,
        LocalSharedContentCategoryBar provides tabBar,
    ) {
        MediaLibraryRoute(
            tiles = tiles,
            history = history,
            controller = controller,
            appState = appState,
            category = active,
            onBack = onBack,
            onJumpToMessage = onJumpToMessage,
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SharedContentCategoryTabs(
    categories: List<SharedContentCategory>,
    selected: SharedContentCategory,
    onSelect: (SharedContentCategory) -> Unit,
) {
    val selectedIndex = categories.indexOf(selected).coerceAtLeast(0)
    SecondaryScrollableTabRow(
        selectedTabIndex = selectedIndex,
        edgePadding = 16.dp,
    ) {
        categories.forEach { category ->
            // The Links tab can appear during a tap on the tab after it, which must then not open Links.
            key(category) {
                Tab(
                    selected = category == selected,
                    onClick = { onSelect(category) },
                    modifier = Modifier.testTag("shared.category.${category.name}"),
                    text = { Text(stringResource(category.titleRes)) },
                )
            }
        }
    }
}

/**
 * Lists only categories with something in them, from the loaded window or MDK's whole attachment [history] (null while
 * it is read). With nothing shared the section is omitted.
 */
@Suppress("FunctionNaming")
@Composable
internal fun SharedContentCategories(
    tiles: SharedMediaTiles,
    history: Set<AttachmentCategoryFfi>?,
    onOpen: (SharedContentCategory) -> Unit,
    modifier: Modifier = Modifier,
) {
    val categories = tiles.sharedCategories(history)
    if (categories.isEmpty()) return

    SettingsSection(stringResource(R.string.shared_content_in_chat))
    SettingsGroup(modifier = modifier) {
        categories.forEach { category ->
            row(key = category.name) {
                val icon =
                    when (category) {
                        SharedContentCategory.Media -> R.drawable.ic_image
                        SharedContentCategory.Links -> R.drawable.ic_link
                        SharedContentCategory.Documents -> R.drawable.ic_description
                        SharedContentCategory.Voice -> R.drawable.ic_voice_note
                    }
                SettingsLink(
                    context = it,
                    routeKey = "media-$category",
                    title = stringResource(category.titleRes),
                    // Only links have a complete count; attachment history is paged, so those rows stay title-only.
                    subtitle =
                        if (category == SharedContentCategory.Links) {
                            pluralStringResource(R.plurals.shared_item_count, tiles.urls.size, tiles.urls.size)
                        } else {
                            null
                        },
                    leading = { SettingsLeadingIcon(icon) },
                    modifier = Modifier.testTag("shared.category.${category.name}"),
                    onClick = { onOpen(category) },
                )
            }
        }
    }
}

/**
 * Shared settings frame with the media-only filter chips (shown when [showFilters]), which a non-null [selectionBar]
 * replaces while selecting; native content retains its scroll owner.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun SharedContentScaffold(
    category: SharedContentCategory,
    filter: SharedVisualFilter,
    onFilter: (SharedVisualFilter) -> Unit,
    onBack: () -> Unit,
    loading: Boolean,
    paging: GroupAttachmentState? = null,
    onLoadMore: () -> Unit = {},
    selectionBar: (@Composable () -> Unit)? = null,
    filterRowAction: @Composable RowScope.() -> Unit = {},
    showFilters: Boolean = true,
    content: @Composable () -> Unit,
) {
    val scaffoldTitle = LocalSharedContentTitle.current ?: stringResource(category.titleRes)
    val categoryBar = LocalSharedContentCategoryBar.current
    SettingsScaffold(title = scaffoldTitle, onBack = onBack) {
        Column(Modifier.fillMaxSize().testTag("shared.destination.${category.name}")) {
            if (selectionBar != null) {
                selectionBar()
            } else {
                categoryBar?.invoke()
                if (category == SharedContentCategory.Media) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (showFilters) {
                                SharedVisualFilter.entries.forEach { value ->
                                    WhiteNoiseFilterChip(
                                        selected = filter == value,
                                        onClick = { onFilter(value) },
                                        label = { Text(stringResource(value.titleRes)) },
                                        modifier = Modifier.testTag("shared.filter.${value.name}"),
                                    )
                                }
                            }
                        }
                        filterRowAction()
                    }
                }
            }
            if (loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.shared_content_loading), Modifier.padding(16.dp))
                    }
                }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            }
            if (paging != null && (!loading || paging.initialized)) AttachmentLibraryFooter(paging, onLoadMore)
        }
    }
}

/** Empty categories describe the loaded conversation window without suggesting all historical media was queried. */
@Suppress("FunctionNaming")
@Composable
internal fun SharedContentEmptyState(label: String) {
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        WhiteNoiseEmptyState(title = label, detail = stringResource(R.string.shared_content_loaded_scope))
    }
}

/** Keeps current-page identity through a projection refresh while withholding all unconfirmed media pages. */
internal class SharedMediaViewerSelection {
    var source by mutableStateOf<Pair<String, Int>?>(null)
        private set

    /** Selects the viewer source page. */
    fun select(
        messageId: String,
        attachmentIndex: Int,
    ) {
        source = messageId to attachmentIndex
    }

    /** Clears the viewer source. */
    fun clear() {
        source = null
    }

    /** Drops a selection whose page vanished once loading settled. */
    fun reconcile(
        loading: Boolean,
        pages: List<MediaViewerPage>,
    ) {
        if (loading) return
        val selected = source ?: return
        if (pages.none { it.messageIdHex == selected.first && it.attachmentIndex == selected.second }) clear()
    }
}
