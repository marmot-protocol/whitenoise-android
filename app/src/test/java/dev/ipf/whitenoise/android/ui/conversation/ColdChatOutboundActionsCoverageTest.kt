package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5877: cold-chat voice capture, attachment queuing, stickers, polls, Wave, group-system
 * reactions, and message edits share `canSendWithSeededMembership` rather than blocking behind `canSendMessages`,
 * while fail-closed safety guards and verified-only moderation delete remain intact.
 */
class ColdChatOutboundActionsCoverageTest {
    /** The shared seeded-member outbound property preserves every fail-closed safety gate. */
    @Test
    fun seededOutboundGatePreservesAllFailClosedSafetyChecks() {
        val policy =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerMessagePolicy.kt",
            )
        val prop =
            policy
                .substringAfter("internal val ConversationController.canSendWithSeededMembership: Boolean")
                .substringBefore("\n\n")
        assertTrue("must guard invite acceptance resolution", "!inviteAcceptanceResolutionPending" in prop)
        assertTrue("must guard blocked leave", "!showsBlockedLeave" in prop)
        assertTrue("must guard blocked DM and pending invite", "!outboundBlockedByBlockOrInvite" in prop)
        assertTrue(
            "must guard unresolved DM peer before verification",
            "!(isDm && !membersVerified && dmPeerAccount == null)" in prop,
        )
        assertTrue("must guard read-only window", "window.allowsSend" in prop)
        assertTrue("must reuse canAcceptReaction seeded membership rule", "canAcceptReaction(" in prop)

        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt")
        val deleteCap = controller.functionBody("deleteCapabilityFor")
        assertTrue("deleteCapabilityFor must keep verified canSendMessages", "canSendMessages" in deleteCap)
    }

    /** Every migrated composer and timeline action uses `canSendWithSeededMembership` instead of `canSendMessages`. */
    @Test
    fun composerAndTimelineActionsUseSeededOutboundGate() {
        val files =
            listOf(
                "src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerMedia.kt",
                "src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerPendingEdit.kt",
                "src/main/java/dev/ipf/whitenoise/android/state/PollConversationActions.kt",
                "src/main/java/dev/ipf/whitenoise/android/state/StickerConversationActions.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaSender.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationTimelineItem.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationVoiceCapture.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/GroupSystemReactionOwner.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/PollMessageActionOwner.kt",
            )
        for (path in files) {
            val source = appModuleSource(path)
            assertTrue("$path must use canSendWithSeededMembership", "canSendWithSeededMembership" in source)
            assertFalse("$path must not gate on canSendMessages", "canSendMessages" in source)
        }
    }
}
