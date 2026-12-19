package dev.ipf.whitenoise.android.ui.chats

import android.content.res.Resources
import android.icu.number.NumberFormatter
import android.icu.text.PluralRules
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.unreadBadgeLabel
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.first
import java.math.BigDecimal

private const val FOLDER_HEADER_SCROLLED_THRESHOLD = 0.01f
private val FOLDER_MANAGER_ICON_SIZE = 18.dp
private const val FOLDER_PILL_MAX_VISIBLE_COUNT = 99
private const val ALL_CHATS_ITEM_KEY = "scope:all"

// Material adds a gap at the empty trailing slot after the combined name and count label.
private val COUNTED_FOLDER_PILL_PADDING = PaddingValues(start = FilterChipDefaults.HorizontalSpacing)

/** Native folder order/rules/counts remain input facts; this row only presents and reveals the selected destination. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongMethod", "LongParameterList", "FunctionNaming", "CyclomaticComplexMethod")
@Composable
internal fun ChatFolderPills(
    chips: List<ChatFolderChipModel>,
    selectedFolderId: String?,
    onSelect: (String?) -> Unit,
    onEditFolder: (String) -> Unit,
    onFolders: (() -> Unit)?,
    modifier: Modifier = Modifier,
    chatsUnreadCount: ULong? = null,
) {
    val headerScrollState = LocalWhiteNoiseHeaderScroll.current?.state
    val scrolled by remember(headerScrollState) {
        derivedStateOf { (headerScrollState?.overlappedFraction ?: 0f) > FOLDER_HEADER_SCROLLED_THRESHOLD }
    }
    val containerColor =
        animateColorAsState(
            if (scrolled) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface,
            label = "Folder row background",
        )
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val showRoot = chips.none { it.unfilteredHome }
    val selectedIndex = chatFolderSelectedIndex(chips, selectedFolderId)
    val listState = rememberLazyListState()
    val folderIds = chips.map { it.folderId }
    val selectedKey = folderIds.getOrNull(selectedIndex - if (showRoot) 1 else 0) ?: ALL_CHATS_ITEM_KEY
    val pillGlide = rememberChatFolderPillGlide(selectedKey, animationsEnabled)
    val pillGlideModifier = rememberChatFolderPillGlideModifier(pillGlide)
    val placementSpec = rememberChatFolderPillPlacementSpec(animationsEnabled)
    LaunchedEffect(selectedIndex, selectedKey, showRoot, folderIds) {
        listState.revealFolder(selectedIndex, selectedKey, animate = animationsEnabled)
    }
    LazyRow(
        state = listState,
        modifier =
            modifier
                .fillMaxWidth()
                .drawBehind { drawRect(containerColor.value) }
                .then(pillGlideModifier)
                .testTag("chats.folders"),
        contentPadding = PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showRoot) {
            item(key = ALL_CHATS_ITEM_KEY) {
                Box(
                    Modifier
                        .trackChatFolderPill(pillGlide, ALL_CHATS_ITEM_KEY)
                        .animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = placementSpec),
                ) {
                    val hide = pillGlide.isGliding
                    AllChatsPill(selectedFolderId == null, chatsUnreadCount, onSelect, chips, onEditFolder, hide)
                }
            }
        }
        items(chips, key = { it.folderId }) { chip ->
            Box(
                Modifier
                    .trackChatFolderPill(pillGlide, chip.folderId)
                    .animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = placementSpec),
            ) {
                ChatFolderPill(
                    label = chatFolderChipLabel(chip),
                    selected = selectedFolderId == chip.folderId || (selectedFolderId == null && chip.unfilteredHome),
                    tag =
                        if (chip.unfilteredHome) {
                            CHAT_LIST_FILTER_CHIP_ALL_TAG
                        } else {
                            chatListFilterChipTag(chip.folderId)
                        },
                    onClick = { onSelect(chip.folderId) },
                    onLongClick = { onEditFolder(chip.folderId) },
                    trailingCount = chip.trailingCount,
                    unreadMessageCount = if (chip.unfilteredScope) chatsUnreadCount else null,
                    suppressAmoledBorder = pillGlide.isGliding,
                )
            }
        }
        if (onFolders != null) {
            item(key = "manage") { manageFoldersButton(onFolders) }
        }
    }
}

/** Trailing 48 dp icon button opening the folder manager sheet. */
@Composable
private fun manageFoldersButton(onFolders: () -> Unit) {
    // A full 48 dp IconButton: a size set outside it would shrink the touch target with the visual.
    IconButton(
        onClick = onFolders,
        modifier =
            Modifier
                .testTag("chats.manageFolders")
                .explainOnLongPress(
                    chatsExplanation(
                        R.string.manage_folders,
                        R.string.explanation_chat_list_manage_folders,
                    ),
                ),
    ) {
        Icon(
            painterResource(R.drawable.ic_bookmark_manager),
            stringResource(R.string.manage_folders),
            Modifier.size(FOLDER_MANAGER_ICON_SIZE),
        )
    }
}

/** Resolves a folder chip's visible label from its custom name or localized system kind. */
@Composable
private fun chatFolderChipLabel(chip: ChatFolderChipModel): String =
    chip.customLabel.ifEmpty {
        when (chip.systemKind) {
            SystemFolderKind.CHATS -> stringResource(R.string.chats)
            SystemFolderKind.UNREAD -> stringResource(R.string.chat_list_filter_unread)
            SystemFolderKind.GROUPS -> stringResource(R.string.chat_list_filter_groups)
            SystemFolderKind.ARCHIVED -> stringResource(R.string.archived)
            null -> ""
        }
    }

/** Keeps a visible selection in place and reveals later folders at the trailing edge. */
private suspend fun LazyListState.revealFolder(
    index: Int,
    key: String,
    animate: Boolean,
) {
    var layout = snapshotFlow { layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
    var folder = layout.visibleItemsInfo.firstOrNull { it.index == index && it.key == key }
    val revealAtEnd = folder == null && index >= layout.visibleItemsInfo.first().index
    if (folder == null) {
        // A lazy row needs to measure the offscreen pill before its width is available.
        scrollToItem(index)
        layout = layoutInfo
        folder = layout.visibleItemsInfo.firstOrNull { it.index == index && it.key == key } ?: return
    }

    val leadingOffset = folder.offset - layout.viewportStartOffset
    val trailingOverflow = folder.offset + folder.size - layout.viewportEndOffset
    val delta =
        when {
            leadingOffset < 0 -> leadingOffset
            trailingOverflow > 0 || revealAtEnd -> minOf(leadingOffset, trailingOverflow)
            else -> 0
        }
    if (delta != 0) {
        if (animate) animateScrollBy(delta.toFloat()) else scrollBy(delta.toFloat())
    }
}

/**
 * One folder destination filter. On AMOLED the active pill uses a gray outline as its selection cue.
 */
@Suppress("LongParameterList", "FunctionNaming")
@Composable
internal fun ChatFolderPill(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    trailingCount: Int = 0,
    unreadMessageCount: ULong? = null,
    labelMaxWidth: Dp? = null,
    suppressAmoledBorder: Boolean = false,
) {
    val resources = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val spokenLabel = emojiPlainText(label)
    val description =
        if (unreadMessageCount != null) {
            remember(resources, locale, spokenLabel, unreadMessageCount) {
                chatsPillAccessibleDescription(resources, spokenLabel, unreadMessageCount)
            }
        } else {
            chatFolderChipAccessibleDescription(spokenLabel, trailingCount)
        }
    val visibleCount =
        unreadMessageCount?.let(::chatsPillVisibleCount)
            ?: trailingCount.takeIf { it > 0 }?.let { if (it > FOLDER_PILL_MAX_VISIBLE_COUNT) "99+" else it.toString() }
    WhiteNoiseFilterChip(
        selected = selected,
        onClick = onClick,
        label = { FolderPillLabel(label, labelMaxWidth, visibleCount, selected) },
        modifier = Modifier.testTag(tag),
        contentDescription = description,
        onLongClick = onLongClick,
        longClickLabel = if (onLongClick == null) null else stringResource(R.string.edit),
        contentPadding = if (visibleCount == null) FilterChipDefaults.ContentPadding else COUNTED_FOLDER_PILL_PADDING,
        animateSelection = true,
        suppressAmoledBorder = suppressAmoledBorder,
    )
}

/**
 * Aligns the smaller count with the folder name's text baseline. Bounded labels can ellipsize while semantics
 * expose the complete name.
 */
@Composable
@Suppress("FunctionNaming")
private fun FolderPillLabel(
    label: String,
    maxWidth: Dp?,
    count: String?,
    selected: Boolean,
) {
    val width = if (maxWidth == null) Modifier else Modifier.widthIn(max = maxWidth)
    Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        // Measure the count first so a long name cannot use all of the pill's available width.
        val labelWidth = if (count == null) width else width.weight(1f, fill = false)
        EmojiLabel(
            label,
            modifier = Modifier.alignByBaseline().then(labelWidth),
            maxLines = if (maxWidth == null) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Text(
                count,
                Modifier.alignByBaseline(),
                color = if (selected) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
}

/** Announces the complete folder label and eligible count even when the visible label is ellipsized. */
@Composable
internal fun chatFolderChipAccessibleDescription(
    label: String,
    trailingCount: Int,
): String =
    if (trailingCount > 0) {
        val countLabel = pluralStringResource(R.plurals.chat_folder_chat_count, trailingCount, trailingCount)
        "$label, $countLabel"
    } else {
        label
    }

/** The root pill; while exclusions split the row it also opens the separate Chats folder's editor. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun AllChatsPill(
    selected: Boolean,
    unreadCount: ULong?,
    onSelect: (String?) -> Unit,
    chips: List<ChatFolderChipModel>,
    onEditFolder: (String) -> Unit,
    suppressAmoledBorder: Boolean = false,
) {
    val chats = chips.firstOrNull { it.systemKind == SystemFolderKind.CHATS }
    ChatFolderPill(
        stringResource(R.string.folder_all_chats),
        selected,
        CHAT_LIST_FILTER_CHIP_ALL_TAG,
        { onSelect(null) },
        onLongClick = chats?.let { folder -> { onEditFolder(folder.folderId) } },
        unreadMessageCount = unreadCount,
        suppressAmoledBorder = suppressAmoledBorder,
    )
}

private const val MAX_EXACT_DOUBLE_INTEGER = 9_007_199_254_740_992uL
private const val LARGE_COUNT_MODULUS = 1_000_000_000uL
private const val LARGE_COUNT_BASE = 1_000_000_000_000uL

/** Visual pill count, exact through 999 and `999+` beyond; accessibility still receives the uncapped native total. */
internal fun chatsPillVisibleCount(count: ULong): String? = if (count == 0uL) null else unreadBadgeLabel(count)

private class CachedLocalePluralFormatter(
    val formatter: android.icu.number.LocalizedNumberFormatter,
    val rules: PluralRules,
    val representatives: Map<String, Int>,
)

private object LocalePluralFormatterCache {
    private const val MAX_ENTRIES = 16
    private val cache = java.util.concurrent.ConcurrentHashMap<String, CachedLocalePluralFormatter>()
    private val candidates = (0..200).toList() + listOf(1_000, 1_000_000, 1_000_000_000, Int.MAX_VALUE)

    /** Returns a cached plural rule and representative sample counts for [locale]. */
    fun forLocale(locale: java.util.Locale): CachedLocalePluralFormatter {
        val key = locale.toLanguageTag()
        cache[key]?.let { return it }
        val rules = PluralRules.forLocale(locale)
        val reps = HashMap<String, Int>(8)
        for (candidate in candidates) {
            val cat = rules.select(candidate.toDouble())
            if (cat !in reps) reps[cat] = candidate
        }
        val created = CachedLocalePluralFormatter(NumberFormatter.withLocale(locale), rules, reps)
        if (cache.size >= MAX_ENTRIES) cache.clear()
        cache.putIfAbsent(key, created)
        return created
    }
}

/** Formats the full native ULong with its locale plural category, including values above Int.MAX_VALUE. */
internal fun chatsPillAccessibleDescription(
    resources: Resources,
    label: String,
    count: ULong,
): String {
    if (count == 0uL) return label
    val locale = resources.configuration.locales[0]
    val cached = LocalePluralFormatterCache.forLocale(locale)
    val fullNumber = cached.formatter.format(BigDecimal(count.toString()))
    val category =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            cached.rules.select(fullNumber)
        } else {
            cached.rules.select(api30PluralRepresentative(count))
        }
    val representative = cached.representatives[category] ?: Int.MAX_VALUE
    val unread =
        resources.getQuantityString(
            R.plurals.chat_pill_unread_messages_count,
            representative,
            fullNumber.toString(),
        )
    return "$label, $unread"
}

/** API 30 ICU accepts doubles only; preserve exact small values and large values' final nine digits. */
private fun api30PluralRepresentative(count: ULong): Double =
    if (count <= MAX_EXACT_DOUBLE_INTEGER) {
        count.toDouble()
    } else {
        (LARGE_COUNT_BASE + count % LARGE_COUNT_MODULUS).toDouble()
    }
