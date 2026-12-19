package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationChannelSpecTest {
    private val agentHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    /** Forgets registered agents and completions so each test starts clean. */
    @After
    fun forgetAgents() {
        AgentSenderRegistry.clearForTest()
        AgentCompletionRegistry.clearForTest()
    }

    private fun senderIsAgent() = AgentSenderRegistry.remember("account", "group", agentHex)

    @Test
    fun directMessageRoutesToTheDirectMessagesChannel() {
        assertEquals(
            NotificationChannelSpec.DIRECT_MESSAGES,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = true),
            ),
        )
    }

    @Test
    fun groupMessageRoutesToTheGroupMessagesChannel() {
        assertEquals(
            NotificationChannelSpec.GROUP_MESSAGES,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false),
            ),
        )
    }

    @Test
    fun reactionRoutesToTheReactionsChannelEvenInADm() {
        // A reaction is a NEW_MESSAGE with an emoji; the emoji wins over the
        // DM/group split so reactions can be muted as one category.
        assertEquals(
            NotificationChannelSpec.REACTIONS,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = true, reactionEmoji = "👍"),
            ),
        )
    }

    @Test
    fun reactionRoutesToTheReactionsChannelInAGroup() {
        assertEquals(
            NotificationChannelSpec.REACTIONS,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false, reactionEmoji = "❤️"),
            ),
        )
    }

    @Test
    fun blankReactionEmojiIsTreatedAsAPlainMessage() {
        // A blank emoji is not a reaction — fall back to the message channels.
        assertEquals(
            NotificationChannelSpec.GROUP_MESSAGES,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false, reactionEmoji = "   "),
            ),
        )
    }

    @Test
    fun emojiThatSanitizesToEmptyIsNotRoutedToReactions() {
        // A reactionEmoji of only sanitizer-stripped code points (here a lone
        // zero-width space) is non-blank to a raw isNullOrBlank() check but
        // empties under clean(). It must NOT land on the REACTIONS channel,
        // else it collides with the conversation's message card identity that
        // the formatter (which uses the sanitized predicate) assigns it.
        val zeroWidthSpace = String(Character.toChars(0x200B))
        assertEquals(
            NotificationChannelSpec.GROUP_MESSAGES,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false, reactionEmoji = zeroWidthSpace),
            ),
        )
    }

    @Test
    fun mentionRoutesToTheMentionsChannelInAGroup() {
        assertEquals(
            NotificationChannelSpec.MENTIONS,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false, isMention = true),
            ),
        )
    }

    @Test
    fun mentionTakesPrecedenceOverTheDmChannel() {
        assertEquals(
            NotificationChannelSpec.MENTIONS,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = true, isMention = true),
            ),
        )
    }

    @Test
    fun reactionTakesPrecedenceOverMention() {
        assertEquals(
            NotificationChannelSpec.REACTIONS,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.NEW_MESSAGE, isDm = false, reactionEmoji = "👍", isMention = true),
            ),
        )
    }

    @Test
    fun agentMessagesRouteToTheQuietAgentRepliesChannelInDirectAndGroupChats() {
        senderIsAgent()
        listOf(true, false).forEach { isDm ->
            assertEquals(
                NotificationChannelSpec.AGENT_REPLIES,
                NotificationChannelSpec.forUpdate(
                    update(NotificationTriggerFfi.NEW_MESSAGE, isDm = isDm),
                ),
            )
        }
        assertEquals(ChannelImportance.LOW, NotificationChannelSpec.AGENT_REPLIES.importance)
    }

    @Test
    fun mentionsAndReactionsKeepTheirChannelsWhenAnAgentSendsThem() {
        senderIsAgent()
        assertEquals(
            NotificationChannelSpec.MENTIONS,
            NotificationChannelSpec.forUpdate(
                update(
                    NotificationTriggerFfi.NEW_MESSAGE,
                    isMention = true,
                ),
            ),
        )
        assertEquals(
            NotificationChannelSpec.REACTIONS,
            NotificationChannelSpec.forUpdate(
                update(
                    NotificationTriggerFfi.NEW_MESSAGE,
                    reactionEmoji = "👍",
                ),
            ),
        )
    }

    /** An agent's final answer to my request posts on Agent completions; one that mentions me stays a mention. */
    @Test
    fun anAgentsFinalAnswerToTheUsersRequestRoutesToAgentCompletionsButAMentionStaysAMention() {
        senderIsAgent()
        AgentCompletionRegistry.remember("account", "group", "MESSAGE")
        val answer = update(NotificationTriggerFfi.NEW_MESSAGE, isDm = true)
        assertEquals(NotificationChannelSpec.AGENT_COMPLETIONS, NotificationChannelSpec.forUpdate(answer))
        assertEquals(NotificationChannelSpec.DIRECT_MESSAGES, NotificationChannelSpec.chatSettingFor(answer))
        val mention = update(NotificationTriggerFfi.NEW_MESSAGE, isDm = true, isMention = true)
        assertEquals(NotificationChannelSpec.MENTIONS, NotificationChannelSpec.forUpdate(mention))
        assertEquals(ChannelImportance.DEFAULT, NotificationChannelSpec.AGENT_COMPLETIONS.importance)
    }

    /** A message from the same agent that is not a recorded completion stays on Agent replies. */
    @Test
    fun anotherMessageFromTheSameAgentStaysOnAgentReplies() {
        senderIsAgent()
        AgentCompletionRegistry.remember("account", "group", "other-message")
        AgentCompletionRegistry.remember("other-account", "group", "message")
        assertEquals(
            NotificationChannelSpec.AGENT_REPLIES,
            NotificationChannelSpec.forUpdate(update(NotificationTriggerFfi.NEW_MESSAGE, isDm = true)),
        )
    }

    @Test
    fun aSenderThatIsNotAnAgentKeepsTheChatChannel() {
        assertEquals(
            NotificationChannelSpec.GROUP_MESSAGES,
            NotificationChannelSpec.forUpdate(update(NotificationTriggerFfi.NEW_MESSAGE, isDm = false)),
        )
    }

    @Test
    fun inviteRoutesToTheInvitesChannel() {
        assertEquals(
            NotificationChannelSpec.INVITES,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.GROUP_INVITE),
            ),
        )
    }

    @Test
    fun removalRoutesToTheDedicatedGroupMembershipChannel() {
        assertEquals(
            NotificationChannelSpec.GROUP_MEMBERSHIP,
            NotificationChannelSpec.forUpdate(
                update(trigger = NotificationTriggerFfi.REMOVED_FROM_GROUP),
            ),
        )
    }

    @Test
    fun channelIdsAreTheFrozenStableContractWithTheOs() {
        // These IDs are a stable contract — changing one discards the user's
        // per-channel overrides, so it's only done deliberately (re-keying to
        // change a live channel's importance) with the old ID retired.
        assertEquals("messages_dm", NotificationChannelSpec.DIRECT_MESSAGES.id)
        assertEquals("messages_group", NotificationChannelSpec.GROUP_MESSAGES.id)
        assertEquals("mentions", NotificationChannelSpec.MENTIONS.id)
        assertEquals("reactions_v2", NotificationChannelSpec.REACTIONS.id)
        assertEquals("invites_v2", NotificationChannelSpec.INVITES.id)
        assertEquals("group_membership_v1", NotificationChannelSpec.GROUP_MEMBERSHIP.id)
        assertEquals("app_updates_v1", NotificationChannelSpec.APP_UPDATES.id)
        assertEquals("agent_replies_v1", NotificationChannelSpec.AGENT_REPLIES.id)
    }

    @Test
    fun launcherBadgeDefaultsOnlyRepresentUnreadMessageAttention() {
        val badgeEligible =
            NotificationChannelSpec.entries
                .filter(NotificationChannelSpec::launcherBadgeByDefault)
                .toSet()

        assertEquals(
            setOf(
                NotificationChannelSpec.DIRECT_MESSAGES,
                NotificationChannelSpec.GROUP_MESSAGES,
                NotificationChannelSpec.MENTIONS,
            ),
            badgeEligible,
        )
    }

    /** Builds an update with the supplied trigger, chat type, reaction and mention. */
    private fun update(
        trigger: NotificationTriggerFfi,
        isDm: Boolean = false,
        reactionEmoji: String? = null,
        isMention: Boolean = false,
    ) = NotificationUpdateFfi(
        isMention = isMention,
        notificationKey = "key",
        conversationKey = "conversation",
        trigger = trigger,
        trafficClass = NotificationTrafficClassFfi.STANDARD,
        accountRef = "account",
        accountIdHex = "account",
        groupIdHex = "group",
        groupName = "General",
        isDm = isDm,
        messageIdHex = "message",
        sender = user(),
        receiver = user(accountIdHex = "account", displayName = "Me"),
        previewText = "Hello",
        timestampMs = 1234,
        isFromSelf = false,
        reactionEmoji = reactionEmoji,
        reactedToPreview = null,
        sticker = null,
    )

    private fun user(
        accountIdHex: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        displayName: String? = null,
    ) = NotificationUserFfi(
        accountIdHex = accountIdHex,
        displayName = displayName,
        pictureUrl = null,
    )
}
