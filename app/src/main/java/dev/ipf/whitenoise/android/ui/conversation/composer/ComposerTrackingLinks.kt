@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.cleanTrackingLinks
import dev.ipf.whitenoise.android.translation.ComposerTranslationPreview
import dev.ipf.whitenoise.android.translation.ComposerTranslationState

internal const val COMPOSER_TRACKING_LINKS_TAG = "conversation.composer.trackingLinks"
internal const val COMPOSER_TRACKING_LINKS_ACTION_TAG = "conversation.composer.trackingLinks.action"

/**
 * Tracking-parameter cleanup for the draft being composed. The editor text is never rewritten; Send hands
 * [outgoing] to the message path once, so a retry of an accepted send reuses the text it already carries.
 * [keep] is the sender's choice to send this draft's links as typed, and clears with the draft.
 */
internal class ComposerTrackingLinks(
    private val keepState: MutableState<Boolean>,
    /** How many links in the current draft would change. */
    val linkCount: Int,
) {
    var keep by keepState

    /** The text to send for [typed]: cleaned unless the sender chose to keep the links as typed. */
    fun outgoing(typed: String): String = if (keep) typed else cleanTrackingLinks(typed).text
}

/** Tracks [text] for links to clean; [owner] keys the Keep choice to a draft or edit session. */
@Composable
internal fun rememberComposerTrackingLinks(
    text: String,
    vararg owner: Any?,
): ComposerTrackingLinks {
    val keep = remember(*owner) { mutableStateOf(false) }
    val linkCount = remember(text) { cleanTrackingLinks(text).links.size }
    LaunchedEffect(text.isBlank()) { if (text.isBlank()) keep.value = false }
    return ComposerTrackingLinks(keep, linkCount)
}

/** The composer's accessory column: the existing reply or attachment preview, the translation line, then the notice. */
internal fun composerAccessoryContent(
    base: (@Composable () -> Unit)?,
    translation: ComposerTranslationState?,
    text: String,
    dictating: Boolean,
    trackingLinks: ComposerTrackingLinks,
): (@Composable () -> Unit)? =
    if (translation == null && trackingLinks.linkCount == 0) {
        base
    } else {
        {
            Column {
                base?.invoke()
                translation?.let {
                    ComposerTranslationPreview(
                        it,
                        text,
                        Modifier.padding(start = 12.dp, end = 8.dp, bottom = 4.dp),
                        dictating = dictating,
                    )
                }
                if (trackingLinks.linkCount > 0) {
                    ComposerTrackingLinksNotice(
                        linkCount = trackingLinks.linkCount,
                        kept = trackingLinks.keep,
                        onToggleKeep = { trackingLinks.keep = !trackingLinks.keep },
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                    )
                }
            }
        }
    }

/** States what Send does to the draft's links and offers to send them as typed, or to clean them again. */
@Composable
internal fun ComposerTrackingLinksNotice(
    linkCount: Int,
    kept: Boolean,
    onToggleKeep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val notice =
        if (kept) {
            pluralStringResource(R.plurals.composer_tracking_links_kept, linkCount, linkCount)
        } else {
            pluralStringResource(R.plurals.composer_tracking_links_removed, linkCount, linkCount)
        }
    Row(
        modifier.fillMaxWidth().testTag(COMPOSER_TRACKING_LINKS_TAG),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            notice,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        val action = stringResource(if (kept) R.string.composer_tracking_links_clean else R.string.composer_tracking_links_keep)
        val description =
            stringResource(
                if (kept) {
                    R.string.composer_tracking_links_clean_description
                } else {
                    R.string.composer_tracking_links_keep_description
                },
            )
        TextButton(
            onClick = onToggleKeep,
            modifier =
                Modifier
                    .semantics { contentDescription = description }
                    .testTag(COMPOSER_TRACKING_LINKS_ACTION_TAG),
        ) {
            Text(action, style = MaterialTheme.typography.labelLarge)
        }
    }
}
