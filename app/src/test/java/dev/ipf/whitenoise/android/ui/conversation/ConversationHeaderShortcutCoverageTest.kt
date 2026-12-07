package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The header's Read aloud toggle writes through the active account only once the chat's account owns mutations. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationHeaderShortcutCoverageTest {
    @Test
    fun headerReadAloudToggleWaitsForTheChatsAccount() {
        val group = conversationTimelineTestGroup()
        val state =
            conversationTimelineTestAppState(
                ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
            )
        val before = state.isConversationAutoRead(group.groupIdHex)
        val foreign =
            ConversationController(
                state,
                group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                accountRefOverride = "notification-account",
            )
        try {
            assertFalse(foreign.isCurrentGroupMutationOwner(state, state.runtimeGeneration))
            toggleHeaderReadAloud(state, foreign, on = before)
            assertEquals(
                "a notification-routed chat must not write before its account lands",
                before,
                state.isConversationAutoRead(group.groupIdHex),
            )
        } finally {
            foreign.onCleared()
        }
        val owner = ConversationController(state, group, initialMemberSnapshot = conversationTimelineMemberSnapshot())
        try {
            assertTrue(owner.isCurrentGroupMutationOwner(state, state.runtimeGeneration))
            toggleHeaderReadAloud(state, owner, on = before)
            assertEquals(!before, state.isConversationAutoRead(group.groupIdHex))
        } finally {
            owner.onCleared()
        }
    }
}
