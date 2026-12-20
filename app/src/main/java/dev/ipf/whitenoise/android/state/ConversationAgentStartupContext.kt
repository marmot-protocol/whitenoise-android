package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationAnchorKindFfi.FIRST_UNREAD
import dev.ipf.marmotkit.ConversationAnchorKindFfi.LATEST
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineRowVisible

private const val OPENING_VISIBLE_ROWS = 15

/** Finds a startup window whose visible context is crowded out by hidden agent activity. */
internal fun InstalledConversationWindow.needsAgentStartupContext(): Boolean {
    val hasMoreContext =
        when (frame.anchor.kind) {
            LATEST -> page.hasMoreBefore
            FIRST_UNREAD -> page.hasMoreBefore || page.hasMoreAfter
            else -> false
        }
    if (!hasMoreContext) return false
    var visible = 0
    var hiddenAgent = 0
    for (row in page.messages) {
        if (conversationTimelineRowVisible(row)) {
            visible++
            if (visible == OPENING_VISIBLE_ROWS) break
        } else if (row.agentItem != null || row.isAgentOwnThreadMessage()) {
            hiddenAgent++
        }
    }
    return visible < OPENING_VISIBLE_ROWS && hiddenAgent > page.messages.size / 2
}

/** Adopts extra context only when it adds visible rows and preserves the native opening anchor. */
internal fun InstalledConversationWindow.addsAgentStartupContextTo(original: InstalledConversationWindow): Boolean =
    preservesOpeningAnchor(original) &&
        page.visibleRowCount() > original.page.visibleRowCount()

/** Counts transcript rows using the same filter as the live timeline. */
private fun TimelinePageFfi.visibleRowCount(): Int = messages.count(::conversationTimelineRowVisible)

/** Keeps the conversation at the latest edge or on the same first unread message. */
private fun InstalledConversationWindow.preservesOpeningAnchor(original: InstalledConversationWindow): Boolean {
    val originalAnchorId = original.anchorMessageId()
    if (originalAnchorId == null || frame.anchor.kind != original.frame.anchor.kind) return false
    return when (frame.anchor.kind) {
        LATEST -> !page.hasMoreAfter && page.messages.any { it.messageIdHex == originalAnchorId }
        FIRST_UNREAD -> anchorMessageId() == originalAnchorId
        else -> false
    }
}

/** Resolves the native page-local anchor index to a message ID. */
private fun InstalledConversationWindow.anchorMessageId(): String? =
    frame.anchor.index
        ?.toInt()
        ?.let(page.messages::getOrNull)
        ?.messageIdHex
