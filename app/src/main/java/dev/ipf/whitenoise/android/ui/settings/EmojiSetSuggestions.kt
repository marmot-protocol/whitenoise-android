@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.EmojiSetSuggestionNotice
import dev.ipf.whitenoise.android.state.EmojiSetSuggestions
import dev.ipf.whitenoise.android.state.EmojiSetsState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilledTonalButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Retries reading the account's emoji list after it failed or some relays did not answer. */
internal const val EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG = "emoji_sets.suggestions.retry"

/** The Install action of the suggested set at [coordinate]. */
internal fun emojiSetSuggestionInstallTestTag(coordinate: String) = "emoji_sets.suggestion.install.$coordinate"

/** What the browser does for the suggestions from the account's emoji list. */
@Immutable
internal class EmojiSetSuggestionActions(
    val onInstall: (EmojiSetFfi) -> Unit,
    val onRetry: () -> Unit,
)

/**
 * The sets the account's own emoji list points to, between Installed and Discover. Each row opens the set's preview;
 * beneath it, the image hosts come before the Install action that contacts them. The section is left out when the
 * list has nothing new to install and its read succeeded.
 */
internal fun LazyListScope.emojiSetSuggestions(
    state: EmojiSetsState,
    suggested: List<EmojiSetFfi>,
    onShow: (EmojiSetFfi) -> Unit,
    actions: EmojiSetSuggestionActions,
    onCancel: () -> Unit,
) {
    if (state.searched) return
    val suggestions = state.suggestions
    if (suggested.isEmpty() && !suggestions.loading && suggestions.notice == null) return
    item(key = "heading.suggested") { SettingsSection(stringResource(R.string.emoji_sets_section_suggested)) }
    if (suggestions.loading || suggestions.notice != null) {
        item(key = "suggested.status") {
            EmojiSetSuggestionStatus(
                suggestions,
                retryEnabled = !state.busy && !state.discovering,
                onRetry = actions.onRetry,
            )
        }
    }
    items(suggested, key = { "suggested.${it.coordinate}" }) { set ->
        EmojiSetSuggestionRow(state, set, onShow, actions.onInstall, onCancel)
    }
}

/** The list read's progress, or why it is incomplete with a Retry that repeats only this read. */
@Composable
private fun EmojiSetSuggestionStatus(
    suggestions: EmojiSetSuggestions,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
) {
    val text =
        when {
            suggestions.loading -> R.string.emoji_sets_suggestions_loading
            suggestions.notice == EmojiSetSuggestionNotice.Error -> R.string.emoji_sets_suggestions_error
            else -> R.string.emoji_sets_suggestions_incomplete
        }
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        if (suggestions.loading) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            )
        }
        SettingsExplainer(
            stringResource(text),
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        )
        if (!suggestions.loading) {
            TextButton(
                onClick = onRetry,
                enabled = retryEnabled,
                modifier =
                    Modifier
                        .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                        .testTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG),
            ) { Text(stringResource(R.string.retry)) }
        }
    }
}

/**
 * One suggested set: its row opens the preview, then its image hosts, then Install or, while it installs, MDK's
 * progress and Cancel. Every row locks while any operation runs, so navigation cannot drop an install.
 */
@Composable
private fun EmojiSetSuggestionRow(
    state: EmojiSetsState,
    set: EmojiSetFfi,
    onShow: (EmojiSetFfi) -> Unit,
    onInstall: (EmojiSetFfi) -> Unit,
    onCancel: () -> Unit,
) {
    val title = set.displayTitle()
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        SettingsGroup {
            row("set") { context ->
                SettingsAction(
                    context = context,
                    title = title,
                    subtitle = pluralStringResource(R.plurals.emoji_sets_item_count, set.emoji.size, set.emoji.size),
                    explanation = stringResource(R.string.explanation_organize_emoji_set),
                    enabled = !state.busy && !state.suggestions.loading,
                    onClick = { onShow(set) },
                    leading = { SettingsLeadingIcon(R.drawable.ic_category) },
                )
            }
        }
        EmojiSetHostDisclosure(set)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            if (state.progress != null && state.suggestions.installing == set.coordinate) {
                EmojiSetInstallProgress(state, onCancel)
            } else {
                val description = stringResource(R.string.emoji_sets_suggestion_install_description, title)
                WhiteNoiseFilledTonalButton(
                    onClick = { onInstall(set) },
                    enabled = !state.busy && !state.suggestions.loading,
                    modifier =
                        Modifier
                            .testTag(emojiSetSuggestionInstallTestTag(set.coordinate))
                            .explainOnLongPress(
                                R.string.emoji_sets_install,
                                R.string.explanation_organize_emoji_install,
                            ).semantics { contentDescription = description },
                ) { Text(stringResource(R.string.emoji_sets_install)) }
            }
        }
    }
}
