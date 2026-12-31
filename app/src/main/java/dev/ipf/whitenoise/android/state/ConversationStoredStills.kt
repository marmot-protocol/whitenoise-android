package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.ui.conversation.media.htmlFileFrames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After a cold start a chat can be there before the thumbnail store was read, and its cards of HTML files could not
 * tell on their first frame that they have a still. The first page waits for the store, but only if [page] has such a
 * file, and not longer than for its event cards.
 */
internal suspend fun ConversationController.awaitStoredStills(page: TimelinePageFfi?) {
    if (hasPublishedAuthoritativeTimeline || page?.messages.orEmpty().none { htmlFileFrames(it).any() }) return
    val prepared = conversationScope?.launch(Dispatchers.IO) { appState.displayThumbnails.prepare() }
    withTimeoutOrNull(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS) { prepared?.join() }
}
