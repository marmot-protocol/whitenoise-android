package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.NotificationSuppression
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNotificationPolicyTest {
    @Test
    fun explicitCategoryChoicesOverrideLegacyModeForGroupsAndDirectMessages() {
        listOf(false, true).forEach { isDm ->
            fun permitted(
                mention: Boolean,
                choice: Boolean?,
                muted: Boolean = false,
            ) = backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "group", isMention = mention, isDm = isDm),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.MENTIONS_ONLY },
                engineMuted = muted,
                categoryEnabled = { _, _, _ -> choice },
            )
            assertFalse(permitted(mention = false, choice = null))
            assertTrue(permitted(mention = true, choice = null))
            assertTrue(permitted(mention = false, choice = true))
            assertFalse(permitted(mention = true, choice = false))
            assertFalse(permitted(mention = false, choice = true, muted = true))
            assertFalse(permitted(mention = true, choice = false, muted = true))
            assertTrue(permitted(mention = true, choice = true, muted = true))
        }
    }

    @Test
    fun categoryFilterReceivesTheClassifiedReactionAndCannotHideMembershipRemoval() {
        var classified: NotificationChannelSpec? = null

        fun permitted(
            trigger: NotificationTriggerFfi,
            reaction: String?,
        ) = backgroundShouldPost(
            update = notificationUpdate(groupIdHex = "group", trigger = trigger, reactionEmoji = reaction),
            categoryEnabled = { _, _, channel ->
                classified = channel
                false
            },
        )
        assertFalse(permitted(NotificationTriggerFfi.NEW_MESSAGE, "👍"))
        assertTrue(classified == NotificationChannelSpec.REACTIONS)
        assertTrue(permitted(NotificationTriggerFfi.REMOVED_FROM_GROUP, null))
    }

    @Test
    fun enablingACategoryNeverBypassesAppLockOrTheActiveConversation() {
        listOf(true, false).forEach { locked ->
            assertFalse(
                LocalNotificationPolicy.shouldPost(
                    update = notificationUpdate(groupIdHex = "group", accountRef = "account", isMention = true),
                    appInForeground = !locked,
                    activeConversationGroupIdHex = "group",
                    activeConversationAccountRef = "account",
                    appLockScreenVisible = locked,
                    categoryEnabled = { _, _, _ -> true },
                ),
            )
        }
    }

    @Test
    fun fullLegacySuppressionCannotBeOverriddenByAnEnabledCategory() {
        assertFalse(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "group", isMention = true),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.NONE },
                categoryEnabled = { _, _, _ -> true },
            ),
        )
    }

    @Test
    fun foregroundActiveConversationNotificationIsSuppressed() {
        assertFalse(foregroundShouldPost(notificationUpdate(groupIdHex = "active-group", accountRef = "account-a")))
    }

    @Test
    fun foregroundOtherConversationNotificationStillPosts() {
        assertTrue(foregroundShouldPost(notificationUpdate(groupIdHex = "other-group", accountRef = "account-a")))
    }

    @Test
    fun foregroundSameGroupDifferentAccountStillPosts() {
        // Both local accounts belong to "active-group". Account A is viewing it;
        // a notification for account B in the same group must NOT be suppressed.
        assertTrue(foregroundShouldPost(notificationUpdate(groupIdHex = "active-group", accountRef = "account-b")))
    }

    @Test
    fun backgroundActiveConversationNotificationStillPosts() {
        assertTrue(
            foregroundShouldPost(
                update = notificationUpdate(groupIdHex = "active-group", accountRef = "account-a"),
                appInForeground = false,
            ),
        )
    }

    @Test
    fun appLockScreenVisibleNotificationIsSuppressed() {
        assertFalse(
            foregroundShouldPost(
                update = notificationUpdate(groupIdHex = "other-group", accountRef = "account-a"),
                appInForeground = false,
                activeGroupIdHex = null,
                activeAccountRef = null,
                appLockScreenVisible = true,
            ),
        )
    }

    @Test
    fun mutedConversationNotificationIsSuppressed() {
        assertFalse(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-a"),
                conversationNotifyMode = mutedGroupOnlyMode,
            ),
        )
    }

    @Test
    fun mutedConversationOnOtherAccountStillPosts() {
        assertTrue(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-b"),
                conversationNotifyMode = mutedGroupOnlyMode,
            ),
        )
    }

    @Test
    fun mentionsOnlyConversationPostsMention() {
        assertTrue(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "quiet-group", accountRef = "account-a", isMention = true),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.MENTIONS_ONLY },
            ),
        )
    }

    @Test
    fun mentionsOnlyConversationSuppressesNonMention() {
        assertFalse(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "quiet-group", accountRef = "account-a", isMention = false),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.MENTIONS_ONLY },
            ),
        )
    }

    @Test
    fun nothingModeSuppressesMentionToo() {
        assertFalse(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-a", isMention = true),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.NONE },
            ),
        )
    }

    /** A durable mute passes a typed direct mention without rewriting the saved host mode. */
    @Test
    fun engineMutedConversationAllowsDirectMentionWithoutChangingSavedMode() {
        assertTrue(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-a", isMention = true),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.MENTIONS_ONLY },
                engineMuted = true,
            ),
        )
    }

    /** Whole-chat mute still rejects ordinary traffic, self-sends, and non-message events. */
    @Test
    fun engineMuteStillSuppressesOrdinarySelfAndNonMessageUpdates() {
        val updates =
            listOf(
                notificationUpdate(groupIdHex = "muted-group", isMention = false),
                notificationUpdate(groupIdHex = "muted-group", isMention = true, isFromSelf = true),
                notificationUpdate(
                    groupIdHex = "muted-group",
                    isMention = true,
                    trigger = NotificationTriggerFfi.MADE_ADMIN,
                ),
            )
        updates.forEach { candidate ->
            assertFalse(backgroundShouldPost(update = candidate, engineMuted = true))
        }
    }

    /** The mention exception never overrides per-member mute or the app lock. */
    @Test
    fun engineMutedDirectMentionStillRespectsMemberMuteAndAppLock() {
        val mention = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-a", isMention = true)
        assertFalse(
            backgroundShouldPost(
                update = mention,
                engineMuted = true,
                senderMutedInGroup = mutedMember(groupIdHex = "muted-group"),
            ),
        )
        assertFalse(
            LocalNotificationPolicy.shouldPost(
                update = mention,
                appInForeground = false,
                activeConversationGroupIdHex = null,
                activeConversationAccountRef = null,
                appLockScreenVisible = true,
                engineMuted = true,
            ),
        )
    }

    @Test
    fun engineUnmutedConversationKeepsLocalModeDecision() {
        // Engine unmuted must not loosen a stricter local mode: NONE still
        // suppresses, and ALL still posts.
        assertFalse(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "muted-group", accountRef = "account-a"),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.NONE },
                engineMuted = false,
            ),
        )
        assertTrue(
            backgroundShouldPost(
                update = notificationUpdate(groupIdHex = "other-group", accountRef = "account-a"),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.ALL },
                engineMuted = false,
            ),
        )
    }

    @Test
    fun removalNotificationIgnoresConversationMutes() {
        assertTrue(
            backgroundShouldPost(
                update =
                    notificationUpdate(
                        groupIdHex = "removed-group",
                        accountRef = "account-a",
                        trigger = NotificationTriggerFfi.REMOVED_FROM_GROUP,
                    ),
                conversationNotifyMode = { _, _ -> ChatNotifyMode.NONE },
                engineMuted = true,
            ),
        )
    }

    @Test
    fun adminRoleNotificationsPostWhenTheConversationAllowsNotifications() {
        ADMIN_ROLE_TRIGGERS.forEach { trigger ->
            assertTrue(
                backgroundShouldPost(
                    update =
                        notificationUpdate(
                            groupIdHex = "admin-role-group",
                            accountRef = "account-a",
                            trigger = trigger,
                        ),
                    conversationNotifyMode = { _, _ -> ChatNotifyMode.ALL },
                ),
            )
        }
    }

    @Test
    fun adminRoleNotificationsRespectConversationMutes() {
        ADMIN_ROLE_TRIGGERS.forEach { trigger ->
            assertFalse(
                backgroundShouldPost(
                    update =
                        notificationUpdate(
                            groupIdHex = "admin-role-group",
                            accountRef = "account-a",
                            trigger = trigger,
                        ),
                    conversationNotifyMode = { _, _ -> ChatNotifyMode.NONE },
                    engineMuted = true,
                ),
            )
        }
    }

    @Test
    fun adminRoleNotificationsNeverPostForDirectMessages() {
        ADMIN_ROLE_TRIGGERS.forEach { trigger ->
            assertFalse(
                backgroundShouldPost(
                    update = notificationUpdate(groupIdHex = "direct-message", trigger = trigger, isDm = true),
                ),
            )
        }
    }

    /** A muted member's ordinary message, mention and reaction all go quiet in that one group. */
    @Test
    fun mutedMemberMessagesMentionsAndReactionsAreSuppressedInThatGroup() {
        assertFalse(
            postsWithMutedMember(notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-a")),
        )
        assertFalse(
            postsWithMutedMember(
                notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-a", isMention = true),
            ),
        )
        assertFalse(
            postsWithMutedMember(
                notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-a", reactionEmoji = "👍"),
            ),
        )
    }

    /** Muting a member is scoped to one group, so the same person still notifies elsewhere. */
    @Test
    fun mutedMemberStillNotifiesInAnotherGroup() {
        assertTrue(postsWithMutedMember(notificationUpdate(groupIdHex = "other-group", accountRef = "account-a")))
    }

    /** Muting a member belongs to one local account, so a second account in the same group is unaffected. */
    @Test
    fun mutedMemberStillNotifiesAnotherLocalAccountInTheSameGroup() {
        assertTrue(
            postsWithMutedMember(notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-b")),
        )
    }

    /** Only the muted member goes quiet; every other member of that group still notifies. */
    @Test
    fun otherMembersOfTheMutedGroupStillNotify() {
        assertTrue(
            postsWithMutedMember(
                notificationUpdate(
                    groupIdHex = "muted-member-group",
                    accountRef = "account-a",
                    sender = notificationUser(accountIdHex = OTHER_SENDER_ID),
                ),
            ),
        )
    }

    /** Membership and admin events are safety-critical, so a per-member mute never touches them. */
    @Test
    fun mutedMemberDoesNotSuppressMembershipOrAdminEvents() {
        listOf(
            NotificationTriggerFfi.REMOVED_FROM_GROUP,
            NotificationTriggerFfi.MADE_ADMIN,
            NotificationTriggerFfi.REMOVED_AS_ADMIN,
            NotificationTriggerFfi.GROUP_INVITE,
        ).forEach { trigger ->
            assertTrue(
                "per-member mute must not suppress $trigger",
                postsWithMutedMember(
                    notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-a", trigger = trigger),
                ),
            )
        }
    }

    /** An update with no sender identity fails open rather than being silenced on another member's behalf. */
    @Test
    fun updateWithoutSenderIdentityFailsOpen() {
        val mutesEverything: GroupSenderMutePredicate = { _, _, _ -> true }
        listOf("", "   ").forEach { blankSender ->
            assertTrue(
                "a blank sender identity must fail open",
                postsWithMutedMember(
                    notificationUpdate(
                        groupIdHex = "muted-member-group",
                        accountRef = "account-a",
                        sender = notificationUser(accountIdHex = blankSender),
                    ),
                    senderMutedInGroup = mutesEverything,
                ),
            )
        }
    }

    /** Direct messages have no per-member dimension, so a stray entry can never silence one. */
    @Test
    fun directMessagesAreNeverSuppressedByAPerMemberMute() {
        val mutesEverything: GroupSenderMutePredicate = { _, _, _ -> true }
        assertTrue(
            postsWithMutedMember(
                notificationUpdate(groupIdHex = "direct-message", accountRef = "account-a", isDm = true),
                senderMutedInGroup = mutesEverything,
            ),
        )
    }

    /** With no per-member mute configured, the default lookup leaves every message posting. */
    @Test
    fun defaultSenderMuteLookupSuppressesNothing() {
        assertTrue(
            backgroundShouldPost(notificationUpdate(groupIdHex = "muted-member-group", accountRef = "account-a")),
        )
    }

    // End-to-end lifecycle checks (issue #821): drive the suppression state
    // through the reported sequences and assert the post decision, so the policy
    // and the lifecycle transitions are pinned together.

    @Test
    fun chatBackgroundedThenSwipedAwayStillNotifiesThatChat() {
        // Open chat A → background → swipe-away from recents.
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "active-group", accountRef = "account-a")
                .onBackground()
                .onTaskRemoved()
        assertTrue(post(state, groupIdHex = "active-group", accountRef = "account-a"))
    }

    @Test
    fun chatBackgroundedThenSwipedAwayStillNotifiesOtherChat() {
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "active-group", accountRef = "account-a")
                .onBackground()
                .onTaskRemoved()
        assertTrue(post(state, groupIdHex = "other-group", accountRef = "account-a"))
    }

    @Test
    fun foregroundedChatStillSuppressesItsOwnMessages() {
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "active-group", accountRef = "account-a")
        assertFalse(post(state, groupIdHex = "active-group", accountRef = "account-a"))
    }

    private fun backgroundShouldPost(
        update: NotificationUpdateFfi,
        conversationNotifyMode: (String, String) -> ChatNotifyMode = { _, _ -> ChatNotifyMode.ALL },
        engineMuted: Boolean = false,
        senderMutedInGroup: GroupSenderMutePredicate = { _, _, _ -> false },
        categoryEnabled: (String, String, NotificationChannelSpec) -> Boolean? = { _, _, _ -> null },
    ): Boolean =
        LocalNotificationPolicy.shouldPost(
            update = update,
            appInForeground = false,
            activeConversationGroupIdHex = null,
            activeConversationAccountRef = null,
            appLockScreenVisible = false,
            conversationNotifyMode = conversationNotifyMode,
            engineMuted = engineMuted,
            senderMutedInGroup = senderMutedInGroup,
            categoryEnabled = categoryEnabled,
        )

    private fun foregroundShouldPost(
        update: NotificationUpdateFfi,
        appInForeground: Boolean = true,
        activeGroupIdHex: String? = "active-group",
        activeAccountRef: String? = "account-a",
        appLockScreenVisible: Boolean = false,
    ): Boolean =
        LocalNotificationPolicy.shouldPost(
            update = update,
            appInForeground = appInForeground,
            activeConversationGroupIdHex = activeGroupIdHex,
            activeConversationAccountRef = activeAccountRef,
            appLockScreenVisible = appLockScreenVisible,
        )

    private fun post(
        state: NotificationSuppression,
        groupIdHex: String,
        accountRef: String,
    ): Boolean =
        foregroundShouldPost(
            update = notificationUpdate(groupIdHex = groupIdHex, accountRef = accountRef),
            appInForeground = state.inForeground,
            activeGroupIdHex = state.activeConversationGroupIdHex,
            activeAccountRef = state.activeConversationAccountRef,
        )

    /** Silences exactly one account/group/member triple, matching the stored preference's scope. */
    private fun mutedMember(
        accountRef: String = "account-a",
        groupIdHex: String = "muted-member-group",
        senderIdHex: String = NotificationFixtureDefaults.SENDER_ACCOUNT_ID_HEX,
    ): GroupSenderMutePredicate =
        { candidateAccount, candidateGroup, candidateSender ->
            candidateAccount == accountRef && candidateGroup == groupIdHex && candidateSender == senderIdHex
        }

    /** Evaluates [update] with a background app and no active conversation, so only mutes can decide. */
    private fun postsWithMutedMember(
        update: NotificationUpdateFfi,
        senderMutedInGroup: GroupSenderMutePredicate = mutedMember(),
    ): Boolean = backgroundShouldPost(update = update, senderMutedInGroup = senderMutedInGroup)

    private companion object {
        const val OTHER_SENDER_ID = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        val ADMIN_ROLE_TRIGGERS =
            listOf(NotificationTriggerFfi.MADE_ADMIN, NotificationTriggerFfi.REMOVED_AS_ADMIN)
        val mutedGroupOnlyMode: (String, String) -> ChatNotifyMode = { accountRef, groupIdHex ->
            if (accountRef == "account-a" && groupIdHex == "muted-group") {
                ChatNotifyMode.NONE
            } else {
                ChatNotifyMode.ALL
            }
        }
    }
}
