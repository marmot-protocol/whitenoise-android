package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DefaultTestNpubPresentationReader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals

/** One loaded and one older local chat, with independently controllable roster reads. */
internal class RecipientSuggestionsFixture {
    private val states = mutableListOf<WhiteNoiseAppState>()
    val controllers = mutableListOf<ChatsController>()
    var listReads = 0
        private set

    /** Stops the controller and state scopes a test started. */
    fun close() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
            it.profileScope.cancel()
        }
    }

    /** One loaded group with [PEER_A] and one older chat with [PEER_B] that only the complete list holds. */
    fun suggestionsState(
        activeAccountRef: String = ACCOUNT_REF,
        olderName: String = "Older group",
        olderArchived: Boolean = false,
        olderRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_B) },
        retainedRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_A) },
        olderRosterById: suspend (String) -> List<AppGroupMemberRecordFfi> = { olderRoster() },
        retainedRow: ChatListRowFfi = chatRow(LOADED),
        seedRetainedRoster: Boolean = true,
        profileRefresh: suspend (String) -> Unit = {},
        profileDisplayName: suspend (String) -> String? = { null },
        olderProfile: UserProfileMetadataFfi? = profile("Older peer"),
        otherAccountLabel: String = OTHER_REF,
        localProfiles: MutableMap<String, UserProfileMetadataFfi> = mutableMapOf(),
        presented: suspend () -> List<PresentedChatRowFfi> = {
            listOf(presentedRow(LOADED), olderRow(olderName, olderArchived))
        },
    ): WhiteNoiseAppState {
        localProfiles[PEER_A] = profile("Retained peer")
        if (olderProfile != null) localProfiles[PEER_B] = olderProfile
        val state =
            emptyAppState(
                profiles = localProfiles,
                profileRefresh = profileRefresh,
                profileDisplayName = profileDisplayName,
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(otherAccountLabel, OTHER_HEX)),
                activeAccountRef = activeAccountRef,
                npubPresentationReader = DefaultTestNpubPresentationReader,
            ).also(states::add)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listReads++
                    presented()
                },
            )
        val older = group(OLDER).copy(name = olderName, archived = olderArchived)
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(older),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, id -> if (id == LOADED) retainedRoster() else olderRosterById(id) },
            ).also(controllers::add)
        controller.applyChatListRow(retainedRow)
        if (seedRetainedRoster) controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        // The list publishes after a delay on the main looper, which nothing advances here.
        controller.recompute(scheduleBackgroundEnrichment = false)
        assertEquals(listOf(LOADED), state.chatListItems.map { it.group.groupIdHex })
        return state
    }

    fun olderRow(
        name: String,
        archived: Boolean,
    ): PresentedChatRowFfi {
        val presented = presentedRow(OLDER)
        val kind = if (name.isEmpty()) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP
        return presented.copy(
            row = presented.row.copy(groupName = name, conversationKind = kind, archived = archived),
        )
    }

    /** The account itself and [peer]. */
    fun roster(peer: String) = listOf(member(ACCOUNT_HEX, local = true), member(peer, local = false))

    companion object {
        const val OTHER_REF = "bob"
        val OTHER_HEX = "b0".repeat(32)
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
    }
}
