package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListAvatarFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DisbandRequestFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi

/** Group and chat-list projections that the JVM `StateRecords` fixtures also inherit. */
internal open class GroupRecords protected constructor() {
    companion object : GroupRecords()

    /** Builds the default V1 media component with optional locator and endpoint overrides. */
    fun encryptedMedia(
        componentId: UInt = 0x8008u,
        component: String = "marmot.group.encrypted-media.v1",
        required: Boolean = true,
        version: EncryptedMediaVersionFfi? = EncryptedMediaVersionFfi.V1,
        mediaFormat: String = "encrypted-media-v1",
        allowedLocatorKinds: List<String> = listOf("blossom-v1"),
        defaultBlobEndpoints: List<AppBlobEndpointFfi> =
            listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.example")),
    ): AppGroupEncryptedMediaComponentFfi =
        AppGroupEncryptedMediaComponentFfi(
            componentId = componentId,
            component = component,
            required = required,
            version = version,
            mediaFormat = mediaFormat,
            allowedLocatorKinds = allowedLocatorKinds,
            defaultBlobEndpoints = defaultBlobEndpoints,
        )

    /** Builds a stable, unread-free chat-list row with explicit overrides for the state under test. */
    fun chatListRow(
        groupIdHex: String,
        pinned: Boolean = false,
        pinnedPosition: UInt? = null,
        archived: Boolean = false,
        pendingConfirmation: Boolean = false,
        lifecycleState: GroupLifecycleStateFfi = GroupLifecycleStateFfi.STABLE,
        disbanding: Boolean = false,
        disbandRequest: DisbandRequestFfi? = null,
        title: String = "Conversation",
        groupName: String = "",
        avatarUrl: String? = null,
        avatar: ChatListAvatarFfi? = null,
        lastMessage: ChatListMessagePreviewFfi? = null,
        unreadCount: ULong = 0uL,
        hasUnread: Boolean = false,
        manuallyMarkedUnread: Boolean = false,
        unreadMentionCount: ULong = 0uL,
        unreadMention: Boolean = false,
        firstUnreadMessageIdHex: String? = null,
        lastReadMessageIdHex: String? = null,
        lastReadTimelineAt: ULong? = null,
        conversationCreatedAt: ULong = 0uL,
        activitySortAt: ULong = 0uL,
        updatedAt: ULong = 1uL,
        selfMembership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        conversationKind: ChatConversationKindFfi = ChatConversationKindFfi.UNKNOWN,
        muted: Boolean = false,
        mutedUntilMs: Long? = null,
        leaveRequestPending: Boolean = false,
        leaveRequestedAtMs: ULong? = null,
        leaveBlocked: Boolean = false,
    ): ChatListRowFfi =
        ChatListRowFfi(
            groupIdHex = groupIdHex,
            pinned = pinned,
            pinnedPosition = pinnedPosition,
            archived = archived,
            pendingConfirmation = pendingConfirmation,
            lifecycleState = lifecycleState,
            disbanding = disbanding,
            disbandRequest = disbandRequest,
            title = title,
            groupName = groupName,
            avatarUrl = avatarUrl,
            avatar = avatar,
            lastMessage = lastMessage,
            unreadCount = unreadCount,
            hasUnread = hasUnread,
            manuallyMarkedUnread = manuallyMarkedUnread,
            unreadMentionCount = unreadMentionCount,
            unreadMention = unreadMention,
            firstUnreadMessageIdHex = firstUnreadMessageIdHex,
            lastReadMessageIdHex = lastReadMessageIdHex,
            lastReadTimelineAt = lastReadTimelineAt,
            conversationCreatedAt = conversationCreatedAt,
            activitySortAt = activitySortAt,
            updatedAt = updatedAt,
            selfMembership = selfMembership,
            conversationKind = conversationKind,
            muted = muted,
            mutedUntilMs = mutedUntilMs,
            leaveRequestPending = leaveRequestPending,
            leaveRequestedAtMs = leaveRequestedAtMs,
            leaveBlocked = leaveBlocked,
        )

    /** Builds group metadata with the same projection defaults for JVM and connected tests. */
    fun groupRecord(
        groupIdHex: String,
        nostrGroupIdHex: String,
        protocolProfile: AppProtocolProfileFfi = AppProtocolProfileFfi.LEGACY,
        endpoint: String = "wss://relay.example",
        profilePresent: Boolean = false,
        name: String = "",
        description: String = "",
        admins: List<String> = emptyList(),
        relays: List<String> = emptyList(),
        avatarUrl: String? = null,
        avatarDim: String? = null,
        avatarThumbhash: String? = null,
        imageHashHex: String? = null,
        encryptedMedia: AppGroupEncryptedMediaComponentFfi = encryptedMedia(),
        disappearingMessageSecs: ULong = 0uL,
        archived: Boolean = false,
        pendingConfirmation: Boolean = false,
        unrecoverable: Boolean = false,
        selfMembership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        leaveRequestPending: Boolean = false,
        leaveRequestedAtMs: ULong? = null,
        leaveBlocked: Boolean = false,
        disbanding: Boolean = false,
        disbandRequest: DisbandRequestFfi? = null,
        disbanded: Boolean = false,
        welcomerAccountIdHex: String? = null,
        viaWelcomeMessageIdHex: String? = null,
    ): AppGroupRecordFfi =
        AppGroupRecordFfi(
            groupIdHex = groupIdHex,
            protocolProfile = protocolProfile,
            endpoint = endpoint,
            profilePresent = profilePresent,
            name = name,
            description = description,
            admins = admins,
            relays = relays,
            nostrGroupIdHex = nostrGroupIdHex,
            avatarUrl = avatarUrl,
            avatarDim = avatarDim,
            avatarThumbhash = avatarThumbhash,
            imageHashHex = imageHashHex,
            encryptedMedia = encryptedMedia,
            disappearingMessageSecs = disappearingMessageSecs,
            archived = archived,
            pendingConfirmation = pendingConfirmation,
            unrecoverable = unrecoverable,
            selfMembership = selfMembership,
            leaveRequestPending = leaveRequestPending,
            leaveRequestedAtMs = leaveRequestedAtMs,
            leaveBlocked = leaveBlocked,
            disbanding = disbanding,
            disbandRequest = disbandRequest,
            disbanded = disbanded,
            reinitialized = false,
            successorGroupIdHex = null,
            successorStatus = null,
            welcomerAccountIdHex = welcomerAccountIdHex,
            viaWelcomeMessageIdHex = viaWelcomeMessageIdHex,
        )
}
