package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme

/** Shared builders for the UI tests outside the conversation packages. */
internal object UiOtherFixtures {
    object NoDrafts : DraftPersistence by NoOpDraftPersistence

    /** Copy the result to change a signing or lifecycle flag. */
    fun account(
        label: String,
        accountIdHex: String,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = accountIdHex,
        localSigning = true,
        externalSigning = false,
        signedOut = false,
        running = true,
        unlinked = false,
    )

    fun appState(
        context: Context,
        activeAccountRef: String?,
        accounts: List<AccountSummaryFfi> = emptyList(),
        accountIdHexResolver: suspend (String) -> String? = { null },
        draftStore: DraftStore = DraftStore(NoDrafts),
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = draftStore,
        accountIdHexResolver = accountIdHexResolver,
        accounts = accounts,
        activeAccountRef = activeAccountRef,
    )

    /** A stable, read, unpinned member row; copy the result to change any other field. */
    fun chatListRow(
        groupIdHex: String,
        title: String,
    ) = ChatListRowFfi(
        groupIdHex = groupIdHex,
        pinned = false,
        pinnedPosition = null,
        archived = false,
        pendingConfirmation = false,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
        title = title,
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
        updatedAt = 0uL,
        selfMembership = SelfMembershipFfi.MEMBER,
        conversationKind = ChatConversationKindFfi.UNKNOWN,
        muted = false,
        mutedUntilMs = null,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
    )

    fun encryptedMedia(blobBaseUrl: String = "https://blossom.example") =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints = listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = blobBaseUrl)),
        )

    /** A legacy-profile member group with no profile; copy the result to change any other field. */
    fun groupRecord(
        groupIdHex: String,
        nostrGroupIdHex: String,
    ) = AppGroupRecordFfi(
        groupIdHex = groupIdHex,
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        endpoint = "endpoint",
        profilePresent = false,
        name = "",
        description = "",
        admins = emptyList(),
        relays = emptyList(),
        nostrGroupIdHex = nostrGroupIdHex,
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia = encryptedMedia(),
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
        reinitialized = false,
        successorGroupIdHex = null,
        successorStatus = null,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )
}

/** Sets [content] inside [WhiteNoiseTheme]; a null [darkTheme] follows the system setting like the theme default. */
internal fun ComposeContentTestRule.setUiOtherContent(
    darkTheme: Boolean? = null,
    amoled: Boolean = false,
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) = setContent {
    WhiteNoiseTheme(
        darkTheme = darkTheme ?: isSystemInDarkTheme(),
        amoled = amoled,
        fontScale = fontScale,
        content = content,
    )
}
