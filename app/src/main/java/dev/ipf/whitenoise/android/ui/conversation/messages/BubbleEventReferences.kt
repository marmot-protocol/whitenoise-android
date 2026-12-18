package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.NostrEventReferenceOccurrence
import dev.ipf.whitenoise.android.core.nostrEventReferencesCachedOrScheduleWarm
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver

/**
 * Resolves Nostr event references for a message bubble without crossing UniFFI on Main.
 * Cold tokens schedule one bounded off-main warm and trigger narrow recomposition on settlement.
 */
@Composable
internal fun rememberMessageEventReferences(
    renderMarkdownBody: Boolean,
    document: MarkdownDocumentFfi?,
    resolver: NostrEventCardResolver?,
): List<NostrEventReferenceOccurrence> =
    if (renderMarkdownBody && resolver != null && document != null) {
        nostrEventReferencesCachedOrScheduleWarm(document)
    } else {
        emptyList()
    }
