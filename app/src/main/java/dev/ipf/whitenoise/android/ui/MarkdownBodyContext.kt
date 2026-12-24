package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.scheduleNostrEventReferenceWarms
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier

/**
 * Remembers the [LinkInteractionListener] that routes Markdown link taps to confirmation dialogs,
 * in-app profile sheets, in-app chat links, or external URL launchers. A relay address never opens or connects:
 * a tap copies it through [onCopyLink], or the shared clipboard when the caller has no copy path.
 */
@Suppress("LongParameterList")
@Composable
internal fun rememberMarkdownLinkListener(
    document: MarkdownDocumentFfi,
    context: Context,
    onNostrProfileTap: ((String) -> Unit)?,
    deferLinkActivation: ((() -> Unit) -> Unit)?,
    onWebLinkActivated: ((String) -> Boolean)?,
    inAppLinks: InAppLinkHandler?,
    onConfirmLink: (LinkAnnotation.Clickable) -> Unit,
    onCopyLink: ((String) -> Unit)? = null,
): LinkInteractionListener {
    val clipboard = rememberClipboardCopier()
    val copyToClipboard: (String) -> Unit = remember(clipboard) { { url -> clipboard.copy(url) } }
    val copy = onCopyLink ?: copyToClipboard
    return remember(document, context, onNostrProfileTap, deferLinkActivation, onWebLinkActivated, inAppLinks, copy) {
        LinkInteractionListener { annotation ->
            val activate: () -> Unit = {
                when (annotation) {
                    is LinkAnnotation.Url -> openMarkdownLink(context, annotation.url, onWebLinkActivated)
                    is LinkAnnotation.Clickable ->
                        when {
                            annotation.tag.startsWith(CONFIRM_LINK_TAG_PREFIX) -> onConfirmLink(annotation)
                            annotation.tag.startsWith(NOSTR_PROFILE_LINK_TAG_PREFIX) ->
                                onNostrProfileTap?.invoke(annotation.tag.removePrefix(NOSTR_PROFILE_LINK_TAG_PREFIX))
                            annotation.tag.startsWith(APP_LINK_TAG_PREFIX) ->
                                inAppLinks?.open?.invoke(annotation.tag.removePrefix(APP_LINK_TAG_PREFIX))
                            annotation.tag.startsWith(RELAY_LINK_TAG_PREFIX) ->
                                markdownLinkDestination(annotation)?.let(copy)
                            else -> Unit
                        }
                    else -> Unit
                }
            }
            if (deferLinkActivation != null) deferLinkActivation(activate) else activate()
        }
    }
}

/** Per-document inputs threaded through every block view. */
internal data class MarkdownBodyContext(
    val linkListener: LinkInteractionListener,
    val mentionDisplayName: ((String) -> String?)?,
    val useDecorativeBackgrounds: Boolean,
    val disclosureExpansion: SnapshotStateMap<String, Boolean>,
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
    // A collapsed preview can remove a disclosure while the Markdown body stays mounted.
    val disclosureExpansion = remember(document) { mutableStateMapOf<String, Boolean>() }
    return remember(
        linkListener,
        mentionDisplayName,
        useDecorativeBackgrounds,
        disclosureExpansion,
        hiddenEventIds,
        inAppLinks,
    ) {
        MarkdownBodyContext(
            linkListener,
            mentionDisplayName,
            useDecorativeBackgrounds,
            disclosureExpansion,
            hiddenEventIds,
            inAppLinks?.chatTitle,
        )
    }
}
