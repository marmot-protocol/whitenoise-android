package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.PushRegistrationShareOutcomeFfi
import dev.ipf.marmotkit.PushRegistrationShareStatusFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi

/** A [MarkdownDocumentFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBMarkdown(): MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        blocks = emptyList(),
        truncated = false,
        blankLinesBefore = ByteArray(0),
    )

/** A [AppGroupEncryptedMediaComponentFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBEncryptedMedia(): AppGroupEncryptedMediaComponentFfi =
    AppGroupEncryptedMediaComponentFfi(
        componentId = 0x8008u,
        component = "marmot.group.encrypted-media.v1",
        required = true,
        version = EncryptedMediaVersionFfi.V1,
        mediaFormat = "encrypted-media-v1",
        allowedLocatorKinds = listOf("blossom-v1"),
        defaultBlobEndpoints =
            listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.example")),
    )

/** A [AccountSummaryFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBAccount(
    label: String,
    accountIdHex: String,
): AccountSummaryFfi =
    AccountSummaryFfi(
        label = label,
        accountIdHex = accountIdHex,
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = true,
        unlinked = false,
    )

/** A [TimelineMessageRecordFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBTimelineRecord(): TimelineMessageRecordFfi =
    TimelineMessageRecordFfi(
        clientToken = null,
        hasReports = false,
        poll = null,
        messageIdHex = "",
        sourceMessageIdHex = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        direction = "received",
        groupIdHex = "",
        sender = "",
        plaintext = "",
        contentTokens = stateBMarkdown(),
        kind = 9uL,
        tags = emptyList(),
        sticker = null,
        timelineAt = 1uL,
        receivedAt = 1uL,
        replyToMessageIdHex = null,
        replyPreview = null,
        thread = null,
        mediaJson = null,
        media = emptyList(),
        groupSystem = null,
        agentItem = null,
        agentItemFirstEventMissing = false,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        edit = null,
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        recipientConfirmed = false,
        importedFrom = null,
        historyImportProvenance = null,
    )

/** A [AppGroupRecordFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBGroupRecord(): AppGroupRecordFfi =
    AppGroupRecordFfi(
        groupIdHex = "",
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        endpoint = "wss://relay.example",
        profilePresent = false,
        name = "",
        description = "",
        admins = emptyList(),
        relays = listOf("wss://relay.example"),
        nostrGroupIdHex = "",
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia = stateBEncryptedMedia(),
        disappearingMessageSecs = 0uL,
        archived = false,
        pendingConfirmation = false,
        unrecoverable = false,
        selfMembership = SelfMembershipFfi.MEMBER,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = false,
        disbandRequest = null,
        disbanded = false,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )

/** A [ChatListRowFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBChatRow(): ChatListRowFfi =
    ChatListRowFfi(
        groupIdHex = "",
        pinned = false,
        pinnedPosition = null,
        archived = false,
        pendingConfirmation = false,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
        title = "",
        groupName = "",
        avatarUrl = null,
        avatar = null,
        lastMessage = null,
        unreadCount = 0uL,
        hasUnread = false,
        manuallyMarkedUnread = false,
        unreadMentionCount = 0uL,
        unreadMention = false,
        firstUnreadMessageIdHex = null,
        lastReadMessageIdHex = null,
        lastReadTimelineAt = null,
        conversationCreatedAt = 0uL,
        activitySortAt = 0uL,
        updatedAt = 1uL,
        selfMembership = SelfMembershipFfi.MEMBER,
        conversationKind = ChatConversationKindFfi.UNKNOWN,
        muted = false,
        mutedUntilMs = null,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
    )

/** A [AppMessageRecordFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBMessageRecord(): AppMessageRecordFfi =
    AppMessageRecordFfi(
        messageIdHex = "",
        direction = "sent",
        groupIdHex = "",
        sender = "",
        plaintext = "",
        contentTokens = stateBMarkdown(),
        kind = 9uL,
        tags = emptyList(),
        sticker = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1uL,
        receivedAt = 1uL,
        invalidated = false,
    )

/** A [NotificationUpdateFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBNotificationUpdate(): NotificationUpdateFfi =
    NotificationUpdateFfi(
        notificationKey = "",
        conversationKey = "conversation:account-a:group-a",
        trigger = NotificationTriggerFfi.NEW_MESSAGE,
        trafficClass = NotificationTrafficClassFfi.STANDARD,
        accountRef = "account-a",
        accountIdHex = "",
        groupIdHex = "",
        groupName = null,
        isDm = true,
        isMention = false,
        messageIdHex = null,
        sender = NotificationUserFfi("alice", displayName = "Alice", pictureUrl = null),
        receiver = NotificationUserFfi("self", displayName = "Me", pictureUrl = null),
        previewText = null,
        sticker = null,
        reactionEmoji = null,
        reactedToPreview = null,
        timestampMs = 1L,
        isFromSelf = false,
    )

/** A [ChatListMessagePreviewFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBChatPreview(): ChatListMessagePreviewFfi =
    ChatListMessagePreviewFfi(
        groupSystem = null,
        messageIdHex = "",
        sender = "",
        senderDisplayName = null,
        plaintext = "",
        contentTokens = stateBMarkdown(),
        kind = 9uL,
        sticker = null,
        timelineAt = 100uL,
        retentionSeconds = null,
        retentionExpiresAt = null,
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        attachmentKind = null,
        attachmentCount = 0u,
        deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
    )

/** A [PushRegistrationShareOutcomeFfi] with the values most state tests share; tests copy in what they depend on. */
internal fun stateBShareOutcome(): PushRegistrationShareOutcomeFfi =
    PushRegistrationShareOutcomeFfi(
        status = PushRegistrationShareStatusFfi.COMPLETE,
        attemptedGroups = 0u,
        succeededGroups = 0u,
        failedGroups = 0u,
        pendingGroups = 0u,
    )

/** Draft storage for tests that never read drafts back. */
internal object StateBNoDrafts : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** In-memory draft storage; each instance starts empty. */
internal class StateBMemoryDrafts : DraftPersistence {
    private val values = mutableMapOf<String, String>()

    override fun read(): Map<String, String> = values.toMap()

    override fun write(
        key: String,
        value: String?,
    ) {
        if (value == null) values.remove(key) else values[key] = value
    }
}
