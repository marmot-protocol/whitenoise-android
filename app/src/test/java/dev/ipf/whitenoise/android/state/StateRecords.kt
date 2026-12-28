package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.HistoryImportProvenanceFfi
import dev.ipf.marmotkit.HistoryImportSourceFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import dev.ipf.marmotkit.TimelineThreadRefFfi

/** MarmotKit records with neutral defaults, so a state test names only the fields it is about. */
internal object StateRecords : GroupRecords() {
    fun accountSummary(
        label: String,
        accountIdHex: String,
        localSigning: Boolean = true,
        externalSigning: Boolean = false,
        signedOut: Boolean = false,
        running: Boolean = true,
        unlinked: Boolean = false,
    ): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = accountIdHex,
            localSigning = localSigning,
            externalSigning = externalSigning,
            signedOut = signedOut,
            running = running,
            unlinked = unlinked,
        )

    fun sendSummary(
        messageIds: List<String>,
        published: UInt = 1u,
        acceptDisposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
        maintenanceDisposition: SendMaintenanceDispositionFfi = SendMaintenanceDispositionFfi.READY,
    ): SendSummaryFfi =
        SendSummaryFfi(
            published = published,
            messageIds = messageIds,
            acceptDisposition = acceptDisposition,
            maintenanceDisposition = maintenanceDisposition,
        )

    fun markdown(
        blocks: List<MarkdownBlockFfi> = emptyList(),
        truncated: Boolean = false,
        blankLinesBefore: ByteArray = ByteArray(0),
    ): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks = blocks,
            truncated = truncated,
            blankLinesBefore = blankLinesBefore,
        )

    fun groupMember(
        memberIdHex: String,
        account: String? = null,
        local: Boolean = false,
    ): AppGroupMemberRecordFfi = AppGroupMemberRecordFfi(memberIdHex = memberIdHex, account = account, local = local)

    fun attachmentReference(
        fileName: String,
        mediaType: String,
        ciphertextSha256: String = "a".repeat(64),
        plaintextSha256: String = "b".repeat(64),
        nonceHex: String = "c".repeat(24),
        locators: List<MediaLocatorFfi> = emptyList(),
        version: EncryptedMediaVersionFfi = EncryptedMediaVersionFfi.V1,
        sourceEpoch: ULong = 1uL,
        sourceEpochIdentity: String? = null,
        dim: String? = null,
        thumbhash: String? = null,
    ): MediaAttachmentReferenceFfi =
        MediaAttachmentReferenceFfi(
            locators = locators,
            ciphertextSha256 = ciphertextSha256,
            plaintextSha256 = plaintextSha256,
            nonceHex = nonceHex,
            fileName = fileName,
            mediaType = mediaType,
            version = version,
            sourceEpoch = sourceEpoch,
            sourceEpochIdentity = sourceEpochIdentity,
            dim = dim,
            thumbhash = thumbhash,
        )

    fun chatListPreview(
        messageIdHex: String,
        groupSystem: GroupSystemEventFfi? = null,
        sender: String = "sender",
        senderDisplayName: String? = null,
        plaintext: String = "hello",
        contentTokens: MarkdownDocumentFfi = markdown(),
        kind: ULong = 9uL,
        sticker: StickerRefFfi? = null,
        timelineAt: ULong = 10uL,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        deleted: Boolean = false,
        deletionSource: DeletionSourceFfi = DeletionSourceFfi.UNKNOWN,
        attachmentKind: ChatListAttachmentKindFfi? = null,
        attachmentCount: UInt = 0u,
        deliveryState: ChatListMessageDeliveryStateFfi = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
    ): ChatListMessagePreviewFfi =
        ChatListMessagePreviewFfi(
            groupSystem = groupSystem,
            messageIdHex = messageIdHex,
            sender = sender,
            senderDisplayName = senderDisplayName,
            plaintext = plaintext,
            contentTokens = contentTokens,
            kind = kind,
            sticker = sticker,
            timelineAt = timelineAt,
            retentionSeconds = retentionSeconds,
            retentionExpiresAt = retentionExpiresAt,
            deleted = deleted,
            deletionSource = deletionSource,
            attachmentKind = attachmentKind,
            attachmentCount = attachmentCount,
            deliveryState = deliveryState,
        )

    fun messageRecord(
        messageIdHex: String,
        direction: String = "received",
        groupIdHex: String = "group",
        sender: String = "sender",
        plaintext: String = "hi",
        contentTokens: MarkdownDocumentFfi = markdown(),
        kind: ULong = 9uL,
        tags: List<MessageTagFfi> = emptyList(),
        sticker: StickerRefFfi? = null,
        sourceEpoch: ULong? = null,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        recordedAt: ULong = 1uL,
        receivedAt: ULong = 1uL,
        invalidated: Boolean = false,
    ): AppMessageRecordFfi =
        AppMessageRecordFfi(
            messageIdHex = messageIdHex,
            direction = direction,
            groupIdHex = groupIdHex,
            sender = sender,
            plaintext = plaintext,
            contentTokens = contentTokens,
            kind = kind,
            tags = tags,
            sticker = sticker,
            sourceEpoch = sourceEpoch,
            retentionSeconds = retentionSeconds,
            retentionExpiresAt = retentionExpiresAt,
            recordedAt = recordedAt,
            receivedAt = receivedAt,
            invalidated = invalidated,
        )

    fun timelineRecord(
        messageIdHex: String,
        groupIdHex: String,
        timelineAt: ULong,
        receivedAt: ULong,
        reactions: TimelineReactionSummaryFfi,
        clientToken: String? = null,
        hasReports: Boolean = false,
        poll: PollProjectionFfi? = null,
        sourceMessageIdHex: String? = null,
        sourceEpoch: ULong? = null,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        direction: String = "sent",
        sender: String = "alice",
        plaintext: String = "hello",
        contentTokens: MarkdownDocumentFfi = markdown(),
        kind: ULong = 9uL,
        tags: List<MessageTagFfi> = emptyList(),
        sticker: StickerRefFfi? = null,
        replyToMessageIdHex: String? = null,
        replyPreview: TimelineReplyPreviewFfi? = null,
        thread: TimelineThreadRefFfi? = null,
        mediaJson: String? = null,
        media: List<MediaAttachmentOutcomeFfi> = emptyList(),
        groupSystem: GroupSystemEventFfi? = null,
        agentItem: AgentItemFfi? = null,
        agentItemFirstEventMissing: Boolean = false,
        edit: TimelineEditSummaryFfi? = null,
        deleted: Boolean = false,
        deletionSource: DeletionSourceFfi = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex: String? = null,
        invalidationStatus: String? = null,
        recipientConfirmed: Boolean = false,
        importedFrom: HistoryImportSourceFfi? = null,
        historyImportProvenance: HistoryImportProvenanceFfi? = null,
    ): TimelineMessageRecordFfi =
        TimelineMessageRecordFfi(
            clientToken = clientToken,
            hasReports = hasReports,
            poll = poll,
            messageIdHex = messageIdHex,
            sourceMessageIdHex = sourceMessageIdHex,
            sourceEpoch = sourceEpoch,
            retentionSeconds = retentionSeconds,
            retentionExpiresAt = retentionExpiresAt,
            direction = direction,
            groupIdHex = groupIdHex,
            sender = sender,
            plaintext = plaintext,
            contentTokens = contentTokens,
            kind = kind,
            tags = tags,
            sticker = sticker,
            timelineAt = timelineAt,
            receivedAt = receivedAt,
            replyToMessageIdHex = replyToMessageIdHex,
            replyPreview = replyPreview,
            thread = thread,
            mediaJson = mediaJson,
            media = media,
            groupSystem = groupSystem,
            agentItem = agentItem,
            agentItemFirstEventMissing = agentItemFirstEventMissing,
            reactions = reactions,
            edit = edit,
            deleted = deleted,
            deletionSource = deletionSource,
            deletedByMessageIdHex = deletedByMessageIdHex,
            invalidationStatus = invalidationStatus,
            recipientConfirmed = recipientConfirmed,
            importedFrom = importedFrom,
            historyImportProvenance = historyImportProvenance,
        )
}

/** The message id of the only row in this controller's timeline. */
internal val ConversationController.soleTimelineMessageId: String
    get() = timeline.single().record.messageIdHex
