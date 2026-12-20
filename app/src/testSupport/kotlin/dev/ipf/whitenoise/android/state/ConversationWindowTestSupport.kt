package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi.DONE
import dev.ipf.marmotkit.ConversationAnchorKindFfi.FIRST_UNREAD
import dev.ipf.marmotkit.ConversationAnchorKindFfi.LATEST
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationHeaderFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader

/** A conversation window sidecar whose prepared header carries [title]; everything else is empty and stable. */
internal fun conversationTestFrame(
    title: String,
    draftRevision: MessageDraftRevisionFfi,
): ConversationWindowFrame =
    ConversationWindowFrame(
        revision = ConversationWindowRevisionFfi("test", 1uL),
        header =
            ConversationHeaderFfi(
                selected =
                    ConversationPresentationFfi(
                        title = PresentationTextFfi.Literal(title),
                        avatar = SelectedAvatarFfi.Placeholder("group", PresentationSourceFfi.GROUP_FALLBACK),
                        titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                        avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                        peerId = null,
                        resolution = PresentationResolutionFfi.FALLBACK,
                    ),
                memberCount = 2uL,
                archived = false,
                epoch = 1uL,
                lifecycle = GroupLifecycleStateFfi.STABLE,
                disbanding = false,
                unrecoverable = false,
                avatarAsset = null,
                capabilities =
                    ConversationCapabilitiesFfi(
                        participation = ConversationParticipationFfi.ACTIVE,
                        isSelfAdmin = false,
                        isLastAdmin = false,
                        canSend = true,
                        canInvite = false,
                        canEditGroup = false,
                        canLeave = true,
                        requiresSelfDemoteBeforeLeave = false,
                        canCancelLeave = false,
                        canEnableDisbanding = false,
                        canDisband = false,
                    ),
            ),
        identities = emptyMap(),
        readState =
            ConversationOpenReadStateFfi(
                initialized = true,
                lastReadMessageIdHex = null,
                lastReadTimelineAt = null,
                manuallyMarkedUnread = false,
                unreadCount = 0uL,
                unreadMentionCount = 0uL,
                firstUnreadMessageIdHex = null,
            ),
        draft = SelectedMessageDraftFfi(draftRevision, null),
        anchor = ConversationAnchorOutcomeFfi(LATEST, 0u),
        references = emptyMap(),
    )

/** A deterministic mix of completed tool records and chat messages, with no synthetic body parsing. */
internal fun agentStartupRows(
    count: Int,
    hiddenPerVisible: Int = 10,
): List<TimelineMessageRecordFfi> =
    (1..count).map { number ->
        val id = number.toString(16).padStart(64, '0')
        val row = timelineRecord(id, number.toULong(), plaintext = "Message $number")
        if (number % (hiddenPerVisible + 1) == 0) {
            row
        } else {
            row.copy(
                kind = AgentItemReader.ITEM_KIND,
                agentItem =
                    AgentItemFfi(
                        version = 1uL,
                        state = DONE,
                        title = "Tool",
                        harness = "codex",
                        itemId = id,
                        seq = 0uL,
                        itemType = "tool",
                        fieldsJson = "{}",
                        session = null,
                        turn = null,
                        startedByMessageIdHex = null,
                        settles = emptyList(),
                        alerts = false,
                    ),
            )
        }
    }

/** Builds a bounded opening page with the same anchor and read metadata as the production window seam. */
internal fun agentStartupWindow(
    rows: List<TimelineMessageRecordFfi>,
    frame: ConversationWindowFrame,
    hasMoreBefore: Boolean = true,
    firstUnreadId: String? = null,
): InstalledConversationWindow {
    val kind = if (firstUnreadId == null) LATEST else FIRST_UNREAD
    val anchorIndex =
        if (firstUnreadId == null) rows.lastIndex else rows.indexOfFirst { it.messageIdHex == firstUnreadId }
    return InstalledConversationWindow(
        TimelinePageFfi(messages = rows, hasMoreBefore = hasMoreBefore, hasMoreAfter = firstUnreadId != null),
        frame.copy(
            anchor = ConversationAnchorOutcomeFfi(kind, anchorIndex.toUInt()),
            readState = frame.readState.copy(firstUnreadMessageIdHex = firstUnreadId),
        ),
    )
}
