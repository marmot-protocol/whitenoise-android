@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.EmojiSetNotice
import dev.ipf.whitenoise.android.state.EmojiSetsState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Renders progress, including the browser's opening sync, and the typed result of the most recent operation. */
@Composable
internal fun EmojiSetStatus(
    state: EmojiSetsState,
    syncing: Boolean = false,
    showProgress: Boolean = true,
    onCancel: (() -> Unit)? = null,
) {
    if (showProgress) EmojiSetStatusProgress(state, syncing, onCancel)
    val notice =
        when (state.notice) {
            EmojiSetNotice.Error -> R.string.emoji_sets_error
            EmojiSetNotice.NotFound -> R.string.emoji_sets_not_found
            EmojiSetNotice.Changed -> R.string.emoji_sets_changed
            EmojiSetNotice.Cancelled -> R.string.emoji_sets_cancelled
            EmojiSetNotice.DiscoveryIncomplete -> R.string.emoji_sets_discovery_incomplete
            null -> null
        }
    notice?.let { SettingsExplainer(stringResource(it)) }
    state.installedWithSkips?.let { SettingsExplainer(pluralStringResource(R.plurals.emoji_sets_skipped, it, it)) }
}

/** Uses the install's Cancel surface when provided, otherwise the existing browser/preview progress bar. */
@Composable
private fun EmojiSetStatusProgress(
    state: EmojiSetsState,
    syncing: Boolean,
    onCancel: (() -> Unit)?,
) {
    val progress = state.progress
    val modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
    if (progress != null && onCancel != null) {
        Column(modifier) { EmojiSetInstallProgress(state, onCancel) }
    } else if (progress != null && progress.totalEmoji > 0u) {
        LinearProgressIndicator(
            progress = { progress.completedEmoji.toFloat() / progress.totalEmoji.toFloat() },
            modifier = modifier,
        )
    } else if (state.busy || syncing) {
        LinearProgressIndicator(modifier = modifier)
    }
}
