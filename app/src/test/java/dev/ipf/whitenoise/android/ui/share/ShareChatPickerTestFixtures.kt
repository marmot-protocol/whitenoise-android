package dev.ipf.whitenoise.android.ui.share

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures

internal const val ACCOUNT_REF = "alice"
internal val ACCOUNT_HEX = "a0".repeat(32)
internal val PEER_A = "b1".repeat(32)
internal val PEER_B = "b2".repeat(32)
internal val GROUP_A = "c2".repeat(32)
internal val GROUP_B = "c3".repeat(32)

/** The fixture's retained window holds every chat, with no additional account-wide rows. */
internal fun completeRetainedChatList() =
    ChatListLiveSubscriptions(
        openChatListWindow = { _, _ -> error("No live window in the retained-chat fixture") },
        openChats = { _, _ -> error("No live feed in the retained-chat fixture") },
        presentedChatList = { _, _ -> emptyList() },
    )

internal fun appStateWithDirectChat(
    groupId: String,
    peerId: String,
    profiles: MutableMap<String, UserProfileMetadataFfi> = mutableMapOf(),
    profileRefresh: suspend (String) -> Unit = {},
): WhiteNoiseAppState = appStateWithDirectChats(groupId to peerId, profiles = profiles, profileRefresh = profileRefresh)

internal fun appStateWithDirectChats(
    vararg chats: Pair<String, String>,
    profiles: MutableMap<String, UserProfileMetadataFfi> = mutableMapOf(),
    profileRefresh: suspend (String) -> Unit = {},
    accounts: List<AccountSummaryFfi> = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
    activeAccountRef: String = ACCOUNT_REF,
    chatListSubscriptions: ChatListLiveSubscriptions? = null,
): WhiteNoiseAppState {
    val appState =
        emptyAppState(
            profiles = profiles,
            profileRefresh = profileRefresh,
            accounts = accounts,
            activeAccountRef = activeAccountRef,
        )
    appState.liveSubscriptionOverrides.chatList = chatListSubscriptions
    val activeAccountHex = accounts.first { it.label == activeAccountRef }.accountIdHex
    val controller = ChatsController(appState, activeAccountRef) { _, _ -> emptyList() }
    chats.forEach { (groupId, _) -> controller.applyChatListRow(chatRow(groupId)) }
    chats.forEach { (groupId, peerId) ->
        controller.applyLocalGroupDetails(
            record = group(groupId),
            members = listOf(member(activeAccountHex, local = true), member(peerId, local = false)),
        )
    }
    appState.attachChatsController(controller)
    return appState
}

/** Seeds one resolved direct chat into a controller bound to [selfAccountIdHex]'s owner. */
internal fun ChatsController.applyLocalDirectChat(
    groupId: String,
    selfAccountIdHex: String,
    peerId: String,
) {
    applyChatListRow(chatRow(groupId))
    applyLocalGroupDetails(
        record = group(groupId),
        members = listOf(member(selfAccountIdHex, local = true), member(peerId, local = false)),
    )
}

/** Builds an app state whose single chat has no resolved members. */
internal fun appStateWithUnresolvedChat(groupId: String): WhiteNoiseAppState {
    val appState = emptyAppState()
    val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
    controller.applyChatListRow(chatRow(groupId))
    appState.attachChatsController(controller)
    return appState
}

/** Builds a picker state with injectable profile and public key readers and no live subscriptions. */
internal fun emptyAppState(
    profiles: MutableMap<String, UserProfileMetadataFfi> = mutableMapOf(),
    profileRefresh: suspend (String) -> Unit = {},
    profileDisplayName: suspend (String) -> String? = { profiles[it]?.displayName },
    accounts: List<AccountSummaryFfi> = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
    activeAccountRef: String = ACCOUNT_REF,
    chatListSubscriptions: ChatListLiveSubscriptions? = null,
    accountIdHex: suspend (String) -> String? = { null },
    stageShareTextToDraftStore: Boolean = false,
    npubPresentationReader: suspend (String) -> String? = { null },
): WhiteNoiseAppState {
    val draftStore = DraftStore(UiOtherFixtures.NoDrafts)
    return WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext<Context>(),
        draftStore = draftStore,
        accountIdHexResolver = accountIdHex,
        npubPresentationReader = npubPresentationReader,
        accounts = accounts,
        activeAccountRef = activeAccountRef,
        profileReader = { profiles[it] },
        profileDisplayNameReader = profileDisplayName,
        profileRefreshRequest = profileRefresh,
        inboundShareTextStager = if (stageShareTextToDraftStore) draftStore::mergeText else null,
    ).also {
        it.liveSubscriptionOverrides.chatList = chatListSubscriptions
        it.liveSubscriptionOverrides.blockList = { emptyBlockListSubscription() }
        it.runtimeMirrors.blocks.install(BlockListSnapshotFfi(revision = 0uL, users = emptyList()), activeAccountRef)
    }
}

internal fun ComposeContentTestRule.awaitTextDisplayed(text: String) {
    waitUntil(5_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    onNodeWithText(text).assertIsDisplayed()
}

private fun emptyBlockListSubscription(): BlockListSubscriptionInterface =
    object : BlockListSubscriptionInterface {
        override fun snapshot(): BlockListSnapshotFfi = BlockListSnapshotFfi(revision = 0uL, users = emptyList())

        override suspend fun next(): BlockListSnapshotFfi? = null
    }

internal fun profile(
    displayName: String,
    name: String = displayName.lowercase(),
) = UserProfileMetadataFfi(
    name = name,
    displayName = displayName,
    about = null,
    picture = null,
    nip05 = null,
    lud16 = null,
)

/** Builds a running, locally signing account summary with the given label and id. */
internal fun testAccount(
    label: String,
    accountIdHex: String,
) = UiOtherFixtures.account(label, accountIdHex)

internal fun member(
    id: String,
    local: Boolean,
) = AppGroupMemberRecordFfi(memberIdHex = id, account = id, local = local)

internal fun group(groupId: String) =
    UiOtherFixtures.groupRecord(groupId, "nostr-$groupId").copy(
        endpoint = "endpoint-$groupId",
        relays = listOf("wss://relay.example"),
        encryptedMedia = encryptedMedia(),
    )

internal fun chatRow(groupId: String) =
    UiOtherFixtures.chatListRow(groupId, groupId).copy(
        conversationKind = ChatConversationKindFfi.DIRECT,
    )

private fun encryptedMedia() = UiOtherFixtures.encryptedMedia()
