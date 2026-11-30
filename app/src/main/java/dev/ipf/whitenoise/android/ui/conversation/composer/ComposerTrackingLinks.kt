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
import androidx.compose.runtime.rememberUpdatedState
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
    private val translation: ComposerTranslationState?,
    /** How many links in the text Send would deliver now would change. */
    val linkCount: Int,
) {
    var keep by keepState

    /**
     * The text to send for [typed]: its current translation in translate mode, or null while there is none, then
     * cleaned unless the sender chose to keep the links as typed.
     */
    fun outgoing(typed: String): String? {
        val translated = if (translation == null) typed else translation.outgoingFor(typed) ?: return null
        return if (keep) translated else cleanTrackingLinks(translated).text
    }

    /**
     * Clears the editor after an accepted send. Keep clears with the draft, also when a caption's settlement
     * already emptied the field; it stays only when the sender has typed on. False when the editor moved on.
     */
    fun clearAccepted(
        textState: ComposerTextState,
        token: ComposerAcceptanceToken,
    ): Boolean {
        val cleared = textState.clearAccepted(token)
        val field = textState.valueState.value
        if (cleared || field.text.isEmpty()) keep = false
        return cleared
    }
}

/**
 * Tracks the text Send will clean: [translation]'s current result while translate mode is on, else [text].
 * The draft, keyed by [draftOwner], and each edit session keep separate Keep choices, so starting and cancelling an
 * edit leaves the draft's choice as it was.
 */
@Composable
internal fun rememberTrackingLinks(
    text: String,
    translation: ComposerTranslationState?,
    editingMessageId: String?,
    vararg draftOwner: Any?,
): ComposerTrackingLinks {
    val draftKeep = remember(*draftOwner) { mutableStateOf(false) }
    val editKeep = remember(editingMessageId) { mutableStateOf(false) }
    val keep = if (editingMessageId == null) draftKeep else editKeep
    val outgoingText = translation?.outgoingFor(text) ?: text
    val linkCount = remember(outgoingText) { cleanTrackingLinks(outgoingText).links.size }
    // Keyed on blankness alone: cancelling an edit that was cleared must not reset the restored draft's choice.
    val currentKeep by rememberUpdatedState(keep)
    LaunchedEffect(text.isBlank()) { if (text.isBlank()) currentKeep.value = false }
    return ComposerTrackingLinks(keep, translation, linkCount)
}

/** The composer's accessory column: the existing reply or attachment preview, the translation line, then the notice. */
internal fun composerAccessory(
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
        val action =
            stringResource(if (kept) R.string.composer_tracking_links_clean else R.string.composer_tracking_links_keep)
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
