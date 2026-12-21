package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5878: cold-chat agent controls (composer Stop, Needs-you bar, model selector, model-change
 * retry, and non-secret agent requests) use `canSendAgentControl` rather than blocking behind `canSendMessages`,
 * while fail-closed safety guards and verified-roster secret-answer enforcement remain intact.
 */
class AgentColdChatControlsCoverageTest {
    /** `canSendAgentControl` preserves every fail-closed guard and secret answers stay verified-roster-only. */
    @Test
    fun agentControlGatePreservesFailClosedSafetyAndSecretAnswerVerification() {
        val requests =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerAgentRequests.kt",
            )
        val prop =
            requests
                .substringAfter("internal val ConversationController.canSendAgentControl: Boolean")
                .substringBefore("internal suspend fun ConversationController.sendAgentRequest(")
        assertTrue("must guard invite acceptance resolution", "!inviteAcceptanceResolutionPending" in prop)
        assertTrue("must guard blocked leave", "!showsBlockedLeave" in prop)
        assertTrue("must guard blocked DM and pending invite", "!outboundBlockedByBlockOrInvite" in prop)
        assertTrue(
            "must guard unresolved DM peer before verification",
            "!(isDm && !membersVerified && dmPeerAccount == null)" in prop,
        )
        assertTrue("must guard read-only window", "window.allowsSend" in prop)
        assertTrue("must reuse canAcceptReaction seeded membership rule", "canAcceptReaction(" in prop)
        assertTrue("must keep allowsSecretAnswerTo check", "allowsSecretAnswerTo(target.agent)" in requests)
        assertTrue("must keep live secretAnswersAllowed check", "secretAnswersAllowed(true, groupMembers(" in requests)
    }

    /** All five cold-chat agent control owners use `canSendAgentControl` instead of `canSendMessages`. */
    @Test
    fun agentControlsUseSeededAgentControlGate() {
        val files =
            listOf(
                "src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerAgentRequests.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentComposerSelector.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentComposerStop.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentModelComposerNotice.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentRunningBar.kt",
            )
        for (path in files) {
            val source = appModuleSource(path)
            assertTrue("$path must use canSendAgentControl", "canSendAgentControl" in source)
            assertFalse("$path must not gate on canSendMessages", "canSendMessages" in source)
        }
    }
}
