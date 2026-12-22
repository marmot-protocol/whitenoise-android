package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.settings.smartFolderUnresolvedCount
import org.junit.Assert.assertEquals
import org.junit.Test

/** Account-wide hydrated pending-send and unread-mention matching behavior (#5968). */
class SmartFolderAccountFactsMatchingTest {
    /** Builds one leaf condition for [field] and [mode]. */
    private fun condition(
        field: FolderField,
        mode: FolderMode = FolderMode.PRESENT,
    ) = SmartFolderFilter.Condition(field, mode)

    /** Evaluates [filter] against [row] with [facts] and a fixed title. */
    private fun matches(
        filter: SmartFolderFilter,
        row: ChatListItem,
        facts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
    ) = smartFolderMatches(filter, row, facts) { "Release Team" }

    /** Older queued sends match once hydrated, and FolderMode.NONE stays unknown until hydrated. */
    @Test fun hydratedPendingSendsMatchOlderQueuedSendsAndResolveNoneDefinitively() {
        val olderQueued = chatItem("AA", deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED)
        val clean = chatItem("bb")
        val present = condition(FolderField.PENDING_SEND, FolderMode.PRESENT)
        val none = condition(FolderField.PENDING_SEND, FolderMode.NONE)

        // Before hydration: neither PRESENT nor NONE can be decided from a non-sending preview.
        assertEquals(FolderTruth.UNKNOWN, matches(present, olderQueued))
        assertEquals(FolderTruth.UNKNOWN, matches(none, olderQueued))
        assertEquals(FolderTruth.UNKNOWN, matches(none, clean))
        assertEquals(
            2,
            smartFolderUnresolvedCount(
                SmartFolderFilter.Group(children = listOf(none)),
                listOf(olderQueued, clean),
            ) { "Team" },
        )

        // After hydration (including mixed-case hex normalization): both PRESENT and NONE are definitive.
        val hydrated = SmartFolderAccountFacts.of(pendingSends = listOf("  AA  "))
        assertEquals(FolderTruth.TRUE, matches(present, olderQueued, hydrated))
        assertEquals(FolderTruth.FALSE, matches(none, olderQueued, hydrated))
        assertEquals(FolderTruth.FALSE, matches(present, clean, hydrated))
        assertEquals(FolderTruth.TRUE, matches(none, clean, hydrated))
        assertEquals(
            0,
            smartFolderUnresolvedCount(
                SmartFolderFilter.Group(children = listOf(none)),
                listOf(olderQueued, clean),
                hydrated,
            ) { "Team" },
        )

        // Empty hydrated set proves zero pending sends across the account.
        val nonePending = SmartFolderAccountFacts.of(pendingSends = emptyList())
        assertEquals(FolderTruth.TRUE, matches(none, olderQueued, nonePending))
        assertEquals(FolderTruth.FALSE, matches(present, clean, nonePending))

        // Optimistic/live sending preview stays matched even before the next async refresh includes it.
        val optimisticSending = chatItem("cc", deliveryState = ChatListMessageDeliveryStateFfi.PENDING)
        assertEquals(FolderTruth.TRUE, matches(present, optimisticSending, nonePending))
        assertEquals(FolderTruth.FALSE, matches(none, optimisticSending, nonePending))
    }

    /** Hydrated account-wide unread mentions combine cleanly with per-row mention fields. */
    @Test fun hydratedUnreadMentionsCombineWithRowProjection() {
        val noRowMention = chatItem("AA", mention = false)
        val noProjection = chatItem("BB", mention = false).copy(projection = null)
        val rowMention = chatItem("CC", mention = true)
        val present = condition(FolderField.MENTIONS, FolderMode.PRESENT)
        val none = condition(FolderField.MENTIONS, FolderMode.NONE)

        assertEquals(FolderTruth.UNKNOWN, matches(present, noProjection))
        assertEquals(FolderTruth.UNKNOWN, matches(none, noProjection))

        val facts = SmartFolderAccountFacts.of(unreadMentions = listOf("aa", "BB"))
        assertEquals(FolderTruth.TRUE, matches(present, noRowMention, facts))
        assertEquals(FolderTruth.FALSE, matches(none, noRowMention, facts))
        assertEquals(FolderTruth.TRUE, matches(present, noProjection, facts))
        assertEquals(FolderTruth.FALSE, matches(none, noProjection, facts))
        assertEquals(FolderTruth.TRUE, matches(present, rowMention, facts))
        assertEquals(FolderTruth.FALSE, matches(none, rowMention, facts))

        val emptyMentions = SmartFolderAccountFacts.of(unreadMentions = emptyList())
        assertEquals(FolderTruth.FALSE, matches(present, noProjection, emptyMentions))
        assertEquals(FolderTruth.TRUE, matches(none, noProjection, emptyMentions))
    }

    /** Wraps one [condition] in an encoded smart-folder rule. */
    private fun smartRule(condition: SmartFolderFilter.Condition) =
        ChatFolderRule(smartFilter = SmartFolderCodec.encode(SmartFolderFilter.Group(children = listOf(condition))))

    /** Verifies chatFolderChatIds propagates account facts to both smart and legacy mention rules. */
    @Test fun chatFolderChatIdsPropagatesAccountFactsForSmartAndLegacyRules() {
        val olderQueued = chatItem("AA", deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED, unread = true)
        val clean = chatItem("bb", unread = true)
        val rows = listOf(olderQueued, clean)
        val pendingRule = smartRule(condition(FolderField.PENDING_SEND))
        val nonePendingRule = smartRule(condition(FolderField.PENDING_SEND, FolderMode.NONE))
        val facts = SmartFolderAccountFacts.of(pendingSends = listOf("AA"), unreadMentions = listOf("BB"))

        // Before hydration, NONE rule must match nothing automatically.
        assertEquals(
            emptySet<String>(),
            chatFolderChatIds(rows, emptySet(), nonePendingRule, null, { false }, { "Team" }),
        )
        assertEquals(
            setOf("aa"),
            chatFolderChatIds(rows, emptySet(), pendingRule, null, { false }, { "Team" }, accountFacts = facts),
        )
        assertEquals(
            setOf("bb"),
            chatFolderChatIds(rows, emptySet(), nonePendingRule, null, { false }, { "Team" }, accountFacts = facts),
        )
        assertEquals(
            setOf("bb"),
            chatFolderChatIds(
                rows,
                emptySet(),
                ChatFolderRule(unreadMentionsOnly = true, includeMuted = true),
                null,
                { false },
                { "Team" },
                accountFacts = facts,
            ),
        )
    }

    /** Builds a projected chat-list fixture item for [groupIdHex]. */
    private fun chatItem(
        groupIdHex: String,
        deliveryState: ChatListMessageDeliveryStateFfi? = null,
        mention: Boolean = false,
        unread: Boolean = false,
    ): ChatListItem =
        ChatListItem(
            group = group(groupIdHex),
            latest = null,
            otherMemberAccount = null,
            memberCount = 0,
            memberSnapshot = null,
            projection = row(groupIdHex, deliveryState, mention, unread),
        )

    /** Builds a [ChatListRowFfi] fixture with optional preview delivery state and mention flags. */
    private fun row(
        groupIdHex: String,
        deliveryState: ChatListMessageDeliveryStateFfi?,
        mention: Boolean,
        unread: Boolean,
    ) = ChatListRowFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        unreadMentionCount = if (mention) 1uL else 0uL,
        unreadMention = mention,
        groupIdHex = groupIdHex,
        archived = false,
        pendingConfirmation = false,
        title = "Group $groupIdHex",
        groupName = "",
        avatarUrl = null,
        avatar = null,
        lastMessage = deliveryState?.let(::preview),
        unreadCount = if (unread) 1uL else 0uL,
        hasUnread = unread,
        firstUnreadMessageIdHex = null,
        lastReadMessageIdHex = null,
        lastReadTimelineAt = null,
        conversationCreatedAt = 0uL,
        activitySortAt = 0uL,
        updatedAt = 1uL,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        manuallyMarkedUnread = false,
        conversationKind = ChatConversationKindFfi.GROUP,
        muted = false,
        mutedUntilMs = null,
        pinned = false,
        pinnedPosition = null,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
    )

    /** Builds a preview fixture carrying [deliveryState]. */
    private fun preview(deliveryState: ChatListMessageDeliveryStateFfi) =
        ChatListMessagePreviewFfi(
            groupSystem = null,
            messageIdHex = "msg",
            sender = "sender",
            senderDisplayName = null,
            plaintext = "hello",
            contentTokens = EMPTY_MARKDOWN_DOCUMENT,
            kind = 9uL,
            timelineAt = 2uL,
            retentionSeconds = null,
            retentionExpiresAt = null,
            deleted = false,
            deletionSource = DeletionSourceFfi.UNKNOWN,
            attachmentKind = null,
            attachmentCount = 0u,
            deliveryState = deliveryState,
            sticker = null,
        )

    /** Builds a minimal [AppGroupRecordFfi] fixture for [id]. */
    private fun group(id: String) =
        AppGroupRecordFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            groupIdHex = id,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "endpoint-$id",
            name = "",
            description = "",
            admins = emptyList(),
            relays = emptyList(),
            nostrGroupIdHex = "nostr-$id",
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia =
                AppGroupEncryptedMediaComponentFfi(
                    componentId = 0x8008u,
                    component = "marmot.group.encrypted-media.v1",
                    required = true,
                    version = EncryptedMediaVersionFfi.V1,
                    mediaFormat = "encrypted-media-v1",
                    allowedLocatorKinds = listOf("blossom-v1"),
                    defaultBlobEndpoints =
                        listOf(AppBlobEndpointFfi("blossom-v1", "https://blossom.primal.net")),
                ),
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbanded = false,
            reinitialized = false,
            successorGroupIdHex = null,
            successorStatus = null,
            disbandRequest = null,
        )
}
