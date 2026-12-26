package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ProfilePresentationRevision
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListAvatarFetchEligibility
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Whether chat or sender filter options and member snapshots are needed for this search state.
 * Plain text search and non-participant filters do not need roster fan-out or picker projections.
 */
internal fun GlobalSearchState.needsChatOrSenderOptions(): Boolean =
    isOpen &&
        (
            openFilterCategory == GlobalSearchFilterCategory.Chat ||
                openFilterCategory == GlobalSearchFilterCategory.Sender ||
                chatFilters.isNotEmpty() ||
                senderFilters.isNotEmpty()
        )

private class GlobalSearchOptionsRequest

private class GlobalSearchOptionsBoundaryOwner

/**
 * What the pickers of one search offer. [followed] and [withheldChats], the chats of [senderChats] that withhold their
 * pictures, decide which senders show initials (#6279). [rememberGlobalSearchFilterOptions] reads both.
 */
internal data class GlobalSearchFilterScope(
    val folders: List<GlobalSearchFolderOption>,
    val chatChoices: List<ChatListItem>,
    val senderChats: List<ChatListItem>,
    val titleCopy: GroupTitleCopy,
    val selfId: String?,
    val selfLabel: String,
    val accountRef: String?,
    val accountScope: String,
    val followed: FollowedPeople = FollowedPeople.None,
    val withheldChats: Set<String> = emptySet(),
)

private data class GlobalSearchOptionsResult(
    val request: GlobalSearchOptionsRequest,
    val boundary: GlobalSearchOptionsBoundaryOwner,
    val options: GlobalSearchFilterOptions,
)

private data class GlobalSearchOptionsBoundary(
    val accountScope: String,
    val accountRef: String?,
    val selfId: String?,
    val chatIds: Set<String>,
    val senderChatIds: Set<String>,
)

/** Excludes message previews, unread counters and ordering from picker projection ownership. */
private data class GlobalSearchChatChoiceKey(
    val groupId: String,
    val name: String,
    val pendingInviteAccount: String?,
    val selectedTitle: PresentationTextFfi?,
    val projectedTitle: String?,
    val kind: ChatConversationKindFfi?,
    val peer: String?,
    val memberCount: Int,
    val soleSelfMember: Boolean,
    val avatarSeed: String?,
    val avatarUrl: String?,
)

private fun ChatListItem.choiceKey(): GlobalSearchChatChoiceKey =
    GlobalSearchChatChoiceKey(
        canonicalChatListGroupId(group.groupIdHex),
        group.name,
        GroupProjector.inviteAccount(group, presentationOtherMemberAccount, ownerAccountIdHex),
        selectedPresentation?.title,
        projectedTitle,
        projection?.conversationKind,
        presentationOtherMemberAccount,
        presentationMemberCount,
        presentationActiveAccountIsSoleMember,
        selectedAvatarSeed,
        selectedAvatarUrl,
    )

/** Projects the chat-list pickers and refreshes their selected labels while Search is open. */
@Composable
@Suppress("LongParameterList")
internal fun rememberChatListSearchFilterOptions(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    globalSearchState: GlobalSearchState,
    accountFolders: List<ChatFolder>,
    sourceList: List<ChatListItem>,
    scopedSourceList: List<ChatListItem>,
    effectiveFolderChatIds: Set<String>?,
    titleCopy: GroupTitleCopy,
    selfLabel: String,
    onGlobalSearchStateChange: ((GlobalSearchState) -> GlobalSearchState) -> Unit,
): GlobalSearchFilterOptions {
    val folders = accountFolders.map { GlobalSearchFolderOption(it.id, chatFolderDisplayName(it)) }
    val chatChoices =
        remember(sourceList, globalSearchState.chatTypeFilters, effectiveFolderChatIds) {
            restrictToChatIds(
                applyGlobalSearchChatScope(sourceList, globalSearchState.chatTypeFilters, emptySet()),
                effectiveFolderChatIds,
            )
        }
    val options =
        rememberGlobalSearchFilterOptions(
            appState = appState,
            scope =
                GlobalSearchFilterScope(
                    folders = folders,
                    chatChoices = chatChoices,
                    senderChats = scopedSourceList,
                    titleCopy = titleCopy,
                    selfId = controller.boundAccountIdHex(),
                    selfLabel = selfLabel,
                    accountRef = controller.boundAccountRef,
                    accountScope = globalSearchState.accountScopeToken,
                ),
            state = globalSearchState,
        )
    GlobalSearchOptionEffects(
        controller = controller,
        isOpen = globalSearchState.isOpen,
        scopedSourceList = scopedSourceList,
        options = options,
        onGlobalSearchStateChange = onGlobalSearchStateChange,
        state = globalSearchState,
    )
    return options
}

/** Project large local rosters off-main; request identity rejects old account/scope and A–B–A results. */
@Composable
internal fun rememberGlobalSearchFilterOptions(
    appState: WhiteNoiseAppState,
    scope: GlobalSearchFilterScope,
    enabled: Boolean = true,
    state: GlobalSearchState? = null,
): GlobalSearchFilterOptions {
    val active = state?.needsChatOrSenderOptions() ?: enabled
    // Read only while chat/sender options are active so closed or plain-text search skips profile invalidations.
    val profileRevision = if (active) appState.profileRevisionForCompose else null
    val withPeople =
        if (active) {
            val withheld =
                scope.senderChats.filter {
                    appState.chatListAvatarFetchEligibility(it, scope.accountRef).picturesWithheld
                }
            scope.copy(followed = LocalFollowedPeople.current, withheldChats = withheld.mapTo(HashSet()) { it.id })
        } else {
            scope
        }
    return rememberProjectedGlobalSearchFilterOptions(withPeople, profileRevision, active) {
        globalSearchFilterOptions(appState, it)
    }
}

/** Keeps current-scope UI choices during refresh, but never across account, scope or close boundaries. */
@Composable
internal fun rememberProjectedGlobalSearchFilterOptions(
    scope: GlobalSearchFilterScope,
    profileRevision: ProfilePresentationRevision?,
    enabled: Boolean = true,
    project: suspend (GlobalSearchFilterScope) -> GlobalSearchFilterOptions,
): GlobalSearchFilterOptions {
    if (!enabled) return GlobalSearchFilterOptions(folders = scope.folders, loading = true)

    val chatIds =
        remember(scope.chatChoices) {
            scope.chatChoices.mapTo(HashSet(scope.chatChoices.size)) { canonicalChatListGroupId(it.id) }
        }
    val senderChatIds =
        remember(scope.senderChats) {
            scope.senderChats.mapTo(HashSet(scope.senderChats.size)) { canonicalChatListGroupId(it.id) }
        }
    val boundary =
        GlobalSearchOptionsBoundary(
            scope.accountScope,
            scope.accountRef,
            scope.selfId,
            chatIds,
            senderChatIds,
        )
    val choices =
        remember(scope.chatChoices) {
            scope.chatChoices.mapTo(HashSet(scope.chatChoices.size)) { it.choiceKey() }
        }
    val rosters =
        remember(scope.senderChats) {
            scope.senderChats.associate { canonicalChatListGroupId(it.id) to it.memberSnapshot }
        }
    val boundaryOwner = remember(boundary) { GlobalSearchOptionsBoundaryOwner() }
    val people = scope.followed to scope.withheldChats
    val texts = scope.titleCopy to scope.selfLabel
    val request =
        remember(boundaryOwner, choices, rosters, scope.folders, texts, profileRevision, people) {
            GlobalSearchOptionsRequest()
        }
    var result by remember { mutableStateOf<GlobalSearchOptionsResult?>(null) }
    LaunchedEffect(request) {
        val options =
            withContext(Dispatchers.Default) {
                project(scope)
            }
        result = GlobalSearchOptionsResult(request, boundaryOwner, options)
    }
    return result?.takeIf { it.boundary === boundaryOwner }?.let {
        it.options.copy(folders = scope.folders, loading = it.request !== request)
    }
        ?: GlobalSearchFilterOptions(folders = scope.folders, loading = true)
}

/**
 * Requests member snapshots through the controller's bounded roster loader when chat/sender filters
 * need them, and refreshes selected chat and sender labels from the projected [options] while open.
 */
@Composable
@NonRestartableComposable
internal fun GlobalSearchOptionEffects(
    controller: ChatsController,
    isOpen: Boolean,
    scopedSourceList: List<ChatListItem>,
    options: GlobalSearchFilterOptions,
    onGlobalSearchStateChange: ((GlobalSearchState) -> GlobalSearchState) -> Unit,
    state: GlobalSearchState? = null,
) {
    val requestSnapshots = state?.needsChatOrSenderOptions() ?: isOpen
    LaunchedEffect(controller, requestSnapshots, scopedSourceList) {
        if (!requestSnapshots) return@LaunchedEffect
        controller.requestMemberSnapshots(scopedSourceList.map { it.group.groupIdHex })
    }
    LaunchedEffect(isOpen, options) {
        if (!isOpen) return@LaunchedEffect
        onGlobalSearchStateChange { current ->
            if (current.chatFilters.isEmpty() && current.senderFilters.isEmpty()) {
                return@onGlobalSearchStateChange current
            }
            GlobalSearchTransitions.reconcileLabels(
                current,
                options.chats.associate { choice -> choice.id to choice.title },
                options.senders.associate { choice -> choice.id to choice.title },
            )
        }
    }
}
