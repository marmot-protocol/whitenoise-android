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
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ProfilePresentationRevision
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class GlobalSearchOptionsRequest

private class GlobalSearchOptionsBoundaryOwner

internal data class GlobalSearchFilterScope(
    val folders: List<GlobalSearchFolderOption>,
    val chatChoices: List<ChatListItem>,
    val senderChats: List<ChatListItem>,
    val titleCopy: GroupTitleCopy,
    val selfId: String?,
    val selfLabel: String,
    val accountRef: String?,
    val accountScope: String,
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
    val enabled: Boolean,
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

/** Project large local rosters off-main; request identity rejects old account/scope and A–B–A results. */
@Composable
internal fun rememberGlobalSearchFilterOptions(
    appState: WhiteNoiseAppState,
    scope: GlobalSearchFilterScope,
    enabled: Boolean = true,
): GlobalSearchFilterOptions {
    // Read only while open: a closed search must not recompose its caller on every profile update.
    val profileRevision = if (enabled) appState.profileRevisionForCompose else null
    return rememberProjectedGlobalSearchFilterOptions(scope, profileRevision, enabled) {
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
    val boundary =
        GlobalSearchOptionsBoundary(
            scope.accountScope,
            scope.accountRef,
            scope.selfId,
            enabled,
            scope.chatChoices.mapTo(mutableSetOf()) { canonicalChatListGroupId(it.id) },
            scope.senderChats.mapTo(mutableSetOf()) { canonicalChatListGroupId(it.id) },
        )
    val choices = scope.chatChoices.map { it.choiceKey() }.toSet()
    val rosters = scope.senderChats.associate { canonicalChatListGroupId(it.id) to it.memberSnapshot }
    val boundaryOwner = remember(boundary) { GlobalSearchOptionsBoundaryOwner() }
    val request =
        remember(boundaryOwner, choices, rosters, scope.folders, scope.titleCopy, scope.selfLabel, profileRevision) {
            GlobalSearchOptionsRequest()
        }
    var result by remember { mutableStateOf<GlobalSearchOptionsResult?>(null) }
    LaunchedEffect(request) {
        if (!enabled) return@LaunchedEffect
        val options =
            withContext(Dispatchers.Default) {
                project(scope)
            }
        result = GlobalSearchOptionsResult(request, boundaryOwner, options)
    }
    return result?.takeIf { it.boundary === boundaryOwner && enabled }?.let {
        it.options.copy(folders = scope.folders, loading = it.request !== request)
    }
        ?: GlobalSearchFilterOptions(folders = scope.folders, loading = true)
}

/**
 * Requests member snapshots through the controller's bounded roster loader and
 * refreshes selected chat and sender labels from the projected [options] while search is open.
 */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
internal fun GlobalSearchOptionEffects(
    controller: ChatsController,
    isOpen: Boolean,
    scopedSourceList: List<ChatListItem>,
    options: GlobalSearchFilterOptions,
    onGlobalSearchStateChange: ((GlobalSearchState) -> GlobalSearchState) -> Unit,
) {
    LaunchedEffect(controller, isOpen, scopedSourceList) {
        if (!isOpen) return@LaunchedEffect
        controller.requestMemberSnapshots(scopedSourceList.map { it.group.groupIdHex })
    }
    LaunchedEffect(isOpen, options) {
        if (!isOpen) return@LaunchedEffect
        onGlobalSearchStateChange {
            GlobalSearchTransitions.reconcileLabels(
                it,
                options.chats.associate { choice -> choice.id to choice.title },
                options.senders.associate { choice -> choice.id to choice.title },
            )
        }
    }
}
