package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.text.LinkInteractionListener
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.scheduleNostrEventReferenceWarms

/** Per-document inputs threaded through every block view. */
internal data class MarkdownBodyContext(
    val linkListener: LinkInteractionListener,
    val mentionDisplayName: ((String) -> String?)?,
    val useDecorativeBackgrounds: Boolean,
    val hiddenEventIds: Set<String> = emptySet(),
    val chatLinkTitle: ((String) -> String?)? = null,
)

/**
 * Builds the [MarkdownBodyContext] for [document] and schedules bounded public-event candidate warms
 * once per document when [hiddenEventIds] is active so standalone renderers hide repeat tokens.
 */
@Suppress("LongParameterList")
@Composable
internal fun rememberMarkdownBodyContext(
    document: MarkdownDocumentFfi,
    linkListener: LinkInteractionListener,
    mentionDisplayName: ((String) -> String?)?,
    useDecorativeBackgrounds: Boolean,
    hiddenEventIds: Set<String>,
    inAppLinks: InAppLinkHandler?,
): MarkdownBodyContext {
    if (hiddenEventIds.isNotEmpty()) {
        LaunchedEffect(document) { scheduleNostrEventReferenceWarms(document) }
    }
    return remember(linkListener, mentionDisplayName, useDecorativeBackgrounds, hiddenEventIds, inAppLinks) {
        MarkdownBodyContext(
            linkListener,
            mentionDisplayName,
            useDecorativeBackgrounds,
            hiddenEventIds,
            inAppLinks?.chatTitle,
        )
    }
}
