// The page composable and its row model belong together, so the file is named after the page.
@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.core.nameSearchNeedle
import dev.ipf.whitenoise.android.core.withoutAccents
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * One row of a [WhiteNoiseChoicePage]: the value it applies, its label, optional detail, decorative cues before
 * and after the label, and whether it can be chosen at all.
 */
internal data class WhiteNoisePageChoice<T>(
    val value: T,
    val title: String,
    val subtitle: String? = null,
    val leading: (@Composable () -> Unit)? = null,
    val trailing: (@Composable () -> Unit)? = null,
    val accessibilityLabel: String? = null,
    val enabled: Boolean = true,
)

/**
 * The catalog picker from docs/ui-patterns.md: a page with Back for a list someone browses or searches, such as
 * the read-aloud voices or the translation languages. Every value is a Material radio row and the current one is
 * selected, so the selection is clear before anything changes. Tapping a row applies it through [onSelect], the
 * page closes back to its opener and [onDismiss] follows, so the owner always learns the page has gone. Back or the
 * toolbar arrow before a tap keeps the current value. With [searchPlaceholder] set, a search field filters the rows
 * with [matches] (by default a case-insensitive title match). The page scrolls to the current choice when it opens.
 * A [pinned] row, such as a setting's Default, stays above the search field: it never scrolls away or filters out,
 * and its tag uses [PINNED_CHOICE_INDEX].
 */
@Suppress("LongMethod")
@Composable
internal fun <T> WhiteNoiseChoicePage(
    title: String,
    choices: List<WhiteNoisePageChoice<T>>,
    selected: T?,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    searchPlaceholder: String? = null,
    matches: (WhiteNoisePageChoice<T>, String) -> Boolean = { choice, query ->
        withoutAccents(choice.title).contains(nameSearchNeedle(query), ignoreCase = true)
    },
    rowTag: (Int, T) -> String = { index, _ -> "choice_page.row.$index" },
    searchTag: String = WHITE_NOISE_CHOICE_PAGE_SEARCH_TAG,
    emptyText: String? = null,
    pinned: WhiteNoisePageChoice<T>? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    // Each row keeps its index in [choices], so keys and tags stay stable while the search filters.
    val visible =
        remember(choices, query) {
            val trimmed = query.trim()
            val indexed = choices.withIndex().toList()
            if (trimmed.isEmpty()) indexed else indexed.filter { matches(it.value, trimmed) }
        }
    val listState =
        rememberLazyListState(
            initialFirstVisibleItemIndex =
                (choices.indexOfFirst { it.value == selected } - ROWS_ABOVE_SELECTED).coerceAtLeast(0),
        )
    MeasuredPlaybackDialog(
        origin = null,
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        WhiteNoiseScaffold(
            modifier = modifier.fillMaxSize().testTag(WHITE_NOISE_CHOICE_PAGE_TAG),
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = { WhiteNoiseTopBar(title = title, onBack = dismiss) },
        ) { padding ->
            val choiceRow: @Composable (Int, WhiteNoisePageChoice<T>, Modifier) -> Unit = { index, choice, extra ->
                ChoicePageRow(choice, choice.value == selected, extra.testTag(rowTag(index, choice.value))) {
                    onSelect(choice.value)
                    onDismiss()
                }
            }
            Column(Modifier.fillMaxSize().padding(padding)) {
                pinned?.let { choiceRow(PINNED_CHOICE_INDEX, it, Modifier.padding(PinnedRowPadding)) }
                if (searchPlaceholder != null) {
                    WhiteNoiseCompactSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = searchPlaceholder,
                        modifier = Modifier.fillMaxWidth().padding(ChoicePageListPadding).testTag(searchTag),
                    )
                }
                WhiteNoiseLazyColumn(
                    state = listState,
                    modifier = choicePageListModifier(visible.size),
                    contentPadding = ChoicePageListPadding,
                ) {
                    if (visible.isEmpty() && emptyText != null) {
                        item(key = "empty") {
                            Text(
                                emptyText,
                                modifier = Modifier.padding(EmptyChoicePadding),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(visible, key = { it.index }) { (index, choice) -> choiceRow(index, choice, Modifier) }
                }
            }
        }
    }
}

/** Shared selectable-list semantics modifier for [WhiteNoiseChoicePage]. */
private fun choicePageListModifier(count: Int): Modifier =
    Modifier
        .fillMaxSize()
        .selectableGroup()
        .semantics { collectionInfo = CollectionInfo(count, 1) }

/** One radio row of a [WhiteNoiseChoicePage]: a tap runs [onChosen] immediately and closes the page. */
@Composable
private fun <T> PopupSurfaceMotion.ChoicePageRow(
    choice: WhiteNoisePageChoice<T>,
    selected: Boolean,
    modifier: Modifier,
    onChosen: () -> Unit,
) {
    WhiteNoiseChoiceRow(
        title = choice.title,
        selected = selected,
        onClick = { if (acceptsInput) closeNow(onChosen) },
        enabled = choice.enabled && acceptsInput,
        modifier = modifier,
        subtitle = choice.subtitle,
        accessibilityLabel = choice.accessibilityLabel,
        horizontalContentPadding = WhiteNoiseSpacing.Related,
        leading = choice.leading,
        trailing = choice.trailing,
    )
}

/** Shared gutter for the search field and the results below it. */
private val ChoicePageListPadding =
    PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related)

/** Keeps the pinned row on the list rows' inset, above the search field. */
private val PinnedRowPadding =
    PaddingValues(
        start = WhiteNoiseSpacing.CompactScreenMargin,
        end = WhiteNoiseSpacing.CompactScreenMargin,
        top = WhiteNoiseSpacing.Related,
    )

/** Test tag on the page's scaffold. */
internal const val WHITE_NOISE_CHOICE_PAGE_TAG = "choice_page"

/** Test tag on the page's search field. */
internal const val WHITE_NOISE_CHOICE_PAGE_SEARCH_TAG = "choice_page.search"

/** The index [WhiteNoiseChoicePage] passes to its row tag for the pinned row, which is not in its choices. */
internal const val PINNED_CHOICE_INDEX = -1

/** Rows kept above the current choice when the page opens scrolled to it. */
private const val ROWS_ABOVE_SELECTED = 2

private val EmptyChoicePadding =
    PaddingValues(horizontal = WhiteNoiseSpacing.Related, vertical = WhiteNoiseSpacing.CompactScreenMargin)
