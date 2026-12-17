package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures

/** Fully local, named-group projection: no identity keys, relay work or network-backed avatar in these fixtures. */
internal object ChatRowPortFixtures {
    const val ACCOUNT_REF = "row-test-owner"
    val ACCOUNT_HEX = "a".repeat(64)
    const val DRAFT_MENTION_NPUB = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
    const val DRAFT_MENTION_ACCOUNT_HEX = "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
    const val TITLE = "Review group"
    const val PREVIEW = "A local message preview long enough to span two lines at the narrow screen width."

    /** Seeds the known public-key mapping so draft presentation tests do not start MarmotKit. */
    fun draftMentionState(
        context: Context,
        otherAccount: AccountSummaryFfi? = null,
    ): WhiteNoiseAppState =
        state(context, otherAccount).apply {
            profiles.nostrEntityAccountIds.resolve(DRAFT_MENTION_NPUB, rememberMisses = false) {
                DRAFT_MENTION_ACCOUNT_HEX
            }
        }

    /** Builds the state fixture for the test. */
    fun state(
        context: Context,
        otherAccount: AccountSummaryFfi? = null,
    ): WhiteNoiseAppState =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOfNotNull(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX), otherAccount),
            draftStore = DraftStore.forContext(context),
        )

    /** Builds a list item fixture. */
    fun item(
        membership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        pinned: Boolean = false,
        unread: Boolean = false,
        preview: String = PREVIEW,
        retentionSeconds: ULong = 0uL,
        delivery: ChatListMessageDeliveryStateFfi = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
        pending: Boolean = false,
        deletedLastMessage: Boolean = false,
        muted: Boolean = false,
    ): ChatListItem {
        val group =
            groupRecord(membership).copy(
                name = TITLE,
                profilePresent = true,
                disappearingMessageSecs = retentionSeconds,
                pendingConfirmation = pending,
            )
        val projected =
            projectedRow(membership).copy(
                title = TITLE,
                groupName = TITLE,
                pinned = pinned,
                muted = muted,
                unreadCount = if (unread) 3uL else 0uL,
                hasUnread = unread,
                pendingConfirmation = pending,
                conversationKind = ChatConversationKindFfi.GROUP,
                lastMessage =
                    ChatListMessagePreviewFfi(
                        retentionSeconds = null,
                        retentionExpiresAt = null,
                        messageIdHex = "message-row-fixture",
                        sender = "b".repeat(64),
                        senderDisplayName = "Test peer",
                        plaintext = preview,
                        contentTokens =
                            MarkdownDocumentFfi(
                                blocks = emptyList(),
                                truncated = false,
                                blankLinesBefore = ByteArray(0),
                            ),
                        kind = 9uL,
                        timelineAt = (System.currentTimeMillis() / 1000).toULong(),
                        deleted = deletedLastMessage,
                        deletionSource = DeletionSourceFfi.UNKNOWN,
                        attachmentKind = null,
                        attachmentCount = 0u,
                        groupSystem = null,
                        deliveryState = delivery,
                        sticker = null,
                    ),
            )
        return ChatListItem(group, null, null, 3, null, projection = projected)
    }

    /** Builds a projected chat-list row fixture. */
    private fun projectedRow(selfMembership: SelfMembershipFfi) =
        UiOtherFixtures.chatListRow("g1", "Group").copy(updatedAt = 1uL, selfMembership = selfMembership)

    /** Builds a group record fixture. */
    private fun groupRecord(selfMembership: SelfMembershipFfi) =
        UiOtherFixtures.groupRecord("g1", "nostr-g1").copy(
            endpoint = "endpoint-g1",
            encryptedMedia = encryptedMedia(),
            selfMembership = selfMembership,
        )

    /** Builds an encrypted media reference fixture. */
    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")
}
