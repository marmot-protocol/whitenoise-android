package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.GroupSystemEventProvenanceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.StateRecords
import java.util.Base64
import java.util.Locale

internal fun emptyCoreMarkdown(): MarkdownDocumentFfi = StateRecords.markdown()

internal fun emptyCoreReactions(): TimelineReactionSummaryFfi =
    TimelineReactionSummaryFfi(
        byEmoji = emptyList(),
        userReactions = emptyList(),
    )

internal fun coreEncryptedMedia(baseUrl: String = "https://blossom.primal.net"): AppGroupEncryptedMediaComponentFfi =
    StateRecords.encryptedMedia(
        defaultBlobEndpoints = listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = baseUrl)),
    )

internal fun coreChatFolderRow(
    groupIdHex: String,
    unread: Boolean = false,
    dm: Boolean = false,
    archived: Boolean = false,
    membership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
    title: String = "Group $groupIdHex",
): ChatListRowFfi =
    StateRecords.chatListRow(
        groupIdHex = groupIdHex,
        archived = archived,
        title = title,
        unreadCount = if (unread) 1uL else 0uL,
        hasUnread = unread,
        selfMembership = membership,
        conversationKind = if (dm) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP,
    )

internal fun coreChatFolderGroup(
    id: String,
    description: String = "",
    archived: Boolean = false,
    membership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
    baseUrl: String = "https://blossom.primal.net",
): AppGroupRecordFfi =
    StateRecords.groupRecord(
        groupIdHex = id,
        nostrGroupIdHex = "nostr-$id",
        endpoint = "endpoint-$id",
        description = description,
        encryptedMedia = coreEncryptedMedia(baseUrl),
        archived = archived,
        selfMembership = membership,
    )

internal fun coreChatFolderItem(
    groupIdHex: String,
    members: List<String>? = null,
    otherMember: String? = null,
    presentationOtherMember: String? = otherMember,
    unread: Boolean = false,
    description: String = "",
    dm: Boolean = false,
    archived: Boolean = false,
    mention: Boolean = false,
    pinned: Boolean = false,
): ChatListItem =
    ChatListItem(
        group = coreChatFolderGroup(groupIdHex, description, archived),
        latest = null,
        otherMemberAccount = otherMember,
        memberCount = members?.size ?: 0,
        memberSnapshot =
            members?.let { roster ->
                GroupMemberSnapshot(roster.map { AppGroupMemberRecordFfi(it, null, false) })
            },
        presentationOtherMemberAccount = presentationOtherMember,
        projection =
            coreChatFolderRow(groupIdHex, unread, dm, archived).copy(
                unreadMention = mention,
                unreadMentionCount = if (mention) 1uL else 0uL,
                pinned = pinned,
            ),
    )

internal fun coreMessageRecord(
    messageIdHex: String = "message",
    direction: String = "received",
    groupIdHex: String = "group",
    sender: String = "alice",
    plaintext: String = "hello",
    kind: ULong = 9uL,
    tags: List<MessageTagFfi> = emptyList(),
    recordedAt: ULong = 1uL,
    receivedAt: ULong = recordedAt,
    retentionExpiresAt: ULong? = null,
    sticker: StickerRefFfi? = null,
    invalidated: Boolean = false,
): AppMessageRecordFfi =
    StateRecords.messageRecord(
        messageIdHex = messageIdHex,
        direction = direction,
        groupIdHex = groupIdHex,
        sender = sender,
        plaintext = plaintext,
        kind = kind,
        tags = tags,
        sticker = sticker,
        retentionExpiresAt = retentionExpiresAt,
        recordedAt = recordedAt,
        receivedAt = receivedAt,
        invalidated = invalidated,
    )

internal fun coreTimelineRecord(
    messageIdHex: String = "message",
    groupIdHex: String = "group",
    direction: String = "received",
    sender: String = "alice",
    plaintext: String = "hello",
    kind: ULong = 9uL,
    tags: List<MessageTagFfi> = emptyList(),
    timelineAt: ULong = 1uL,
    receivedAt: ULong = timelineAt,
    replyPreview: TimelineReplyPreviewFfi? = null,
    replyToMessageIdHex: String? = replyPreview?.messageIdHex,
    reactions: TimelineReactionSummaryFfi = emptyCoreReactions(),
    deleted: Boolean = false,
    deletedByMessageIdHex: String? = null,
    invalidationStatus: String? = null,
    mediaJson: String? = null,
    media: List<MediaAttachmentOutcomeFfi> = emptyList(),
    groupSystem: GroupSystemEventFfi? = null,
): TimelineMessageRecordFfi =
    StateRecords.timelineRecord(
        messageIdHex = messageIdHex,
        groupIdHex = groupIdHex,
        timelineAt = timelineAt,
        receivedAt = receivedAt,
        reactions = reactions,
        direction = direction,
        sender = sender,
        plaintext = plaintext,
        kind = kind,
        tags = tags,
        replyToMessageIdHex = replyToMessageIdHex,
        replyPreview = replyPreview,
        mediaJson = mediaJson,
        media = media,
        groupSystem = groupSystem,
        deleted = deleted,
        deletedByMessageIdHex = deletedByMessageIdHex,
        invalidationStatus = invalidationStatus,
    )

internal fun coreReplyPreview(
    messageIdHex: String = "parent",
    sender: String = "alice",
    plaintext: String = "parent",
    kind: ULong = 9uL,
    deleted: Boolean = false,
    invalidationStatus: String? = null,
    mediaJson: String? = null,
    media: List<MediaAttachmentReferenceFfi> = emptyList(),
): TimelineReplyPreviewFfi =
    TimelineReplyPreviewFfi(
        retentionSeconds = null,
        retentionExpiresAt = null,
        messageIdHex = messageIdHex,
        sender = sender,
        plaintext = plaintext,
        contentTokens = emptyCoreMarkdown(),
        kind = kind,
        mediaJson = mediaJson,
        media = MessageAttachments.acceptedOutcomes(media),
        replyToMessageIdHex = null,
        thread = null,
        deleted = deleted,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        invalidationStatus = invalidationStatus,
        sticker = null,
    )

internal fun coreMediaReference(
    fileName: String,
    mediaType: String,
    hasLocator: Boolean = true,
    nonceHex: String = "cc".repeat(24),
): MediaAttachmentReferenceFfi =
    StateRecords.attachmentReference(
        fileName = fileName,
        mediaType = mediaType,
        ciphertextSha256 = "aa".repeat(32),
        plaintextSha256 = "bb".repeat(32),
        nonceHex = nonceHex,
        locators =
            if (hasLocator) {
                listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://media.example/blob"))
            } else {
                emptyList()
            },
    )

internal fun coreGroupSystemEventFfi(
    systemType: String,
    text: String = "",
    provenance: GroupSystemEventProvenanceFfi = GroupSystemEventProvenanceFfi.AUTHENTICATED_GROUP_STATE,
    actorAccountIdHex: String? = null,
    subjectAccountIdHex: String? = null,
    actorDisplayName: String? = null,
    subjectDisplayName: String? = null,
    name: String? = null,
    oldName: String? = null,
    oldRetentionSeconds: ULong? = null,
    newRetentionSeconds: ULong? = null,
): GroupSystemEventFfi =
    GroupSystemEventFfi(
        provenance = provenance,
        actorDisplayName = actorDisplayName,
        subjectDisplayName = subjectDisplayName,
        systemType = systemType,
        text = text,
        actorAccountIdHex = actorAccountIdHex,
        subjectAccountIdHex = subjectAccountIdHex,
        name = name,
        oldName = oldName,
        oldRetentionSeconds = oldRetentionSeconds,
        newRetentionSeconds = newRetentionSeconds,
    )

internal fun coreGroupSystemEvent(
    systemType: String,
    text: String = "",
    actor: String? = null,
    subject: String? = null,
    name: String? = null,
    oldName: String? = null,
    oldNameKnown: Boolean = oldName != null,
    oldRetentionSeconds: ULong? = null,
    newRetentionSeconds: ULong? = null,
    fromAuthenticatedStateProjection: Boolean = true,
    actorDisplayName: String? = null,
    subjectDisplayName: String? = null,
): GroupSystemEvent =
    GroupSystemEvent(
        systemType = systemType,
        text = text,
        actor = actor,
        subject = subject,
        name = name,
        oldName = oldName,
        oldNameKnown = oldNameKnown,
        oldRetentionSeconds = oldRetentionSeconds,
        newRetentionSeconds = newRetentionSeconds,
        fromAuthenticatedStateProjection = fromAuthenticatedStateProjection,
        actorDisplayName = actorDisplayName,
        subjectDisplayName = subjectDisplayName,
    )

internal fun trustedContact(
    accountIdHex: String,
    vararg labels: String,
    priority: Int = ImpersonationDetector.PRIORITY_FOLLOW,
    nip05Domain: String? = null,
    nip05: String? = null,
): TrustedContactReference =
    TrustedContactReference(
        accountIdHex = accountIdHex,
        labels = labels.toList(),
        nip05Domain = nip05Domain,
        priority = priority,
        nip05 = nip05,
    )

internal fun detectLookalike(
    candidateHex: String,
    candidateLabels: List<String>,
    trustedContacts: List<TrustedContactReference>,
    trustedAccountIds: Set<String> = trustedContacts.mapTo(mutableSetOf()) { it.accountIdHex },
    candidateNip05: String? = null,
): LookalikeMatch? =
    ImpersonationDetector.detect(
        candidate = LookalikeCandidate(candidateHex, candidateLabels, candidateNip05),
        trustedContacts = trustedContacts,
        trustedAccountIds = trustedAccountIds,
    )

internal fun withDefaultLocale(
    locale: Locale,
    block: () -> Unit,
) {
    val previous = Locale.getDefault()
    Locale.setDefault(locale)
    try {
        block()
    } finally {
        Locale.setDefault(previous)
    }
}

private const val ONE_PIXEL_PNG_BASE64 =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

internal fun onePixelPngBytes(): ByteArray = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
