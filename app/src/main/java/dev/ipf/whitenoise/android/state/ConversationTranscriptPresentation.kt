package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.TranscriptSenderDecoration

/** Whether this controller has account-owned evidence for its transcript chrome. */
internal val ConversationController.hasKnownTranscriptPresentation: Boolean
    get() = isDm || initialMemberSnapshot != null || membersVerified

/** A cold roster failure needs recovery; a failed refresh must retain already-trusted chrome. */
internal val ConversationController.transcriptPresentationNeedsRetry: Boolean
    get() =
        !hasKnownTranscriptPresentation &&
            (memberRosterState == GroupRosterLoadState.FAILED || memberRosterState == GroupRosterLoadState.INCONSISTENT)

/**
 * Transcript-only presentation mode. A two-member MLS group uses the compact
 * direct-message treatment from the first frame when an opening snapshot is
 * available, then follows the freshly verified roster without changing group
 * semantics or membership-sensitive gates.
 */
val ConversationController.usesDirectTranscriptChrome: Boolean
    get() {
        val stableMemberCount =
            if (membersVerified) {
                memberCount
            } else {
                initialMemberSnapshot?.memberCount
            }
        return GroupProjector.usesDirectTranscriptChrome(
            isDirectConversation = isDm,
            memberCount = stableMemberCount ?: 0,
            memberCountStable = stableMemberCount != null,
        )
    }

/** Whether incoming rows in this group omit the outside sender avatar column while keeping sender names. */
internal fun ConversationController.hidesTranscriptSenderAvatars(appState: WhiteNoiseAppState): Boolean =
    !usesDirectTranscriptChrome && appState.wideGroupMessagesInGroup(group.groupIdHex, accountRef = boundAccountRef)

/** Whether a message bubble reserves the outside sender avatar column. */
internal fun ConversationController.reservesTranscriptSenderAvatarSlot(
    appState: WhiteNoiseAppState,
    mine: Boolean,
): Boolean =
    GroupProjector.shouldShowTranscriptSenderAvatar(
        isDm = usesDirectTranscriptChrome,
        mine = mine,
        hideSenderAvatars = hidesTranscriptSenderAvatars(appState),
    )

/** Computes sender name and avatar visibility for one projected bubble row. */
internal fun ConversationController.transcriptSenderDecoration(
    appState: WhiteNoiseAppState,
    record: AppMessageRecordFfi,
    sameSenderAsOlderBubble: Boolean,
    sameSenderAsNewerBubble: Boolean,
): TranscriptSenderDecoration =
    GroupProjector.transcriptSenderDecoration(
        isDm = usesDirectTranscriptChrome,
        mine = isMessageMine(record),
        sameSenderAsOlderBubble = sameSenderAsOlderBubble,
        sameSenderAsNewerBubble = sameSenderAsNewerBubble,
        hideSenderAvatars = hidesTranscriptSenderAvatars(appState),
    )
