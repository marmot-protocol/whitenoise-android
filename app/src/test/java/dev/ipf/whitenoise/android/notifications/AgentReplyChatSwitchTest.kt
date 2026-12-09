package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AgentReplyChatSwitchTest {
    /** A chat's own Group messages switch silences its agent, so the check runs against that channel. */
    @Test
    fun anAgentMessageIsGovernedByTheChatsOwnGroupSwitch() {
        val agentHex = "03".repeat(32)
        AgentSenderRegistry.remember("account-a", "group-a", agentHex)
        try {
            val base = alertBudgetUpdate("agent", 1_000)
            val agent = base.copy(sender = base.sender.copy(accountIdHex = agentHex))
            var checked: NotificationChannelSpec? = null
            val posted =
                LocalNotificationPolicy.shouldPost(
                    update = agent,
                    appInForeground = false,
                    activeConversationGroupIdHex = null,
                    activeConversationAccountRef = null,
                    appLockScreenVisible = false,
                    categoryEnabled = { _, _, channel ->
                        checked = channel
                        false
                    },
                )
            assertFalse(posted)
            assertEquals(NotificationChannelSpec.GROUP_MESSAGES, checked)
            assertEquals(NotificationChannelSpec.AGENT_REPLIES, NotificationChannelSpec.forUpdate(agent))
        } finally {
            AgentSenderRegistry.clearForTest()
        }
    }
}
