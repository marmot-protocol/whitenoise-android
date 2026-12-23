package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.createProfileChatGroup
import dev.ipf.whitenoise.android.state.forwardTargetMembersRevision
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageDirectChatResolution
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatAttemptResult
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorUiState
import dev.ipf.whitenoise.android.ui.chats.newchat.attemptOpenOrStartProfileChat
import dev.ipf.whitenoise.android.ui.chats.newchat.withDmCreationOwner

/** Profile-owned Message status and action. The creation state begins after the existing-chat lookup. */
internal data class ProfileMessageAction(
    val creatingChat: Boolean,
    val error: StartChatErrorUiState?,
    val open: (retryGroupIdHex: String?) -> Unit,
)

/** Keeps lookup, creation, and targeted retry scoped to the same presented account and person. */
@Composable
internal fun rememberProfileMessageAction(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    accountAtOpen: String?,
    npub: String,
    hex: String?,
    messageVisible: Boolean,
    displayTitle: String,
    inviteName: String?,
    onOpenGroup: (ChatListItem, Boolean) -> Unit,
): ProfileMessageAction {
    var creatingChat by remember(owner) { mutableStateOf(false) }
    var startChatError by remember(owner) { mutableStateOf<StartChatErrorUiState?>(null) }
    val profileDmDiagnostic = remember(owner, npub) { DmCreationInteraction() }
    val preparedDirectChat =
        rememberPreparedProfileDirectChat(appState, owner, npub.takeIf { hex != null && messageVisible })
    var resolvingDirectChat by remember(owner) { mutableStateOf(false) }

    /** Opens the direct chat with this profile or creates it. */
    fun openOrCreateProfileChat(retryGroupIdHex: String?) {
        if (!owner.canAct() || resolvingDirectChat) return
        val progressHex = hex ?: return
        startChatError = null
        resolvingDirectChat = true
        val diagnosticAttempt = profileDmDiagnostic.nextAttempt()
        appState.beginChatCreateOpenTiming()
        appState.launchMutation {
            try {
                withDmCreationOwner(diagnosticAttempt, owner::canAct) { markOpened ->
                    when (
                        val result =
                            attemptOpenOrStartProfileChat(
                                npub = npub,
                                progressHex = progressHex,
                                recipientName = displayTitle,
                                retryGroupIdHex = retryGroupIdHex,
                                resolveDirectChat = {
                                    owner.requireCurrent()
                                    preparedDirectChat?.currentResolution(appState.profileDirectChatRevisions())
                                        ?: appState.resolveExistingDirectChat(
                                            npub,
                                            diagnosticAttempt = diagnosticAttempt,
                                        )
                                },
                                createGroup = { reference ->
                                    owner.requireCurrent()
                                    creatingChat = true
                                    appState.createProfileChatGroup(reference)
                                },
                                loadCreatedChatListItem = { id ->
                                    owner.requireCurrent()
                                    creatingChat = true
                                    appState.loadCreatedChatListItem(id)
                                },
                                displayName = appState::displayName,
                                invitationRecipientName = {
                                    appState.contactDisplayNameCachedOrNull(it) ?: inviteName
                                },
                                markCreateOpenStage = appState::markChatCreateOpenStage,
                                abandonCreateOpenTiming = appState::abandonChatCreateOpenTiming,
                                diagnosticAttempt = diagnosticAttempt,
                            )
                    ) {
                        is StartChatAttemptResult.Open ->
                            owner.leave {
                                appState.awaitProfileChatFrame(accountAtOpen, result.item, diagnosticAttempt)
                                markOpened()
                                onOpenGroup(result.item, result.newlyCreated)
                            }
                        is StartChatAttemptResult.Failed -> if (owner.canAct()) startChatError = result.error
                    }
                }
            } finally {
                resolvingDirectChat = false
                creatingChat = false
            }
        }
    }

    return ProfileMessageAction(creatingChat, startChatError, ::openOrCreateProfileChat)
}

/** Attributes the first conversation frame to the profile action's exact account and runtime. */
private fun WhiteNoiseAppState.awaitProfileChatFrame(
    accountAtOpen: String?,
    item: ChatListItem,
    diagnosticAttempt: DmCreationAttempt,
) {
    if (accountAtOpen != null) {
        DmCreationDiagnostics.awaitFrame(accountAtOpen, item.group.groupIdHex, runtimeGeneration, diagnosticAttempt)
    }
}

/** Captures the published cache revisions and the roster epoch that can change before publication. */
internal data class ProfileDirectChatRevisions(
    val chats: Long,
    val members: Long,
    val memberCacheEpoch: Long,
)

/** Revalidates synchronous invalidation as well as Compose-observable cache publication. */
private fun WhiteNoiseAppState.profileDirectChatRevisions() =
    ProfileDirectChatRevisions(
        chats = forwardTargetsRevision,
        members = forwardTargetMembersRevision,
        memberCacheEpoch = chatsController?.memberCacheEpoch ?: 0L,
    )

/** A confirmed existing chat remains usable only while the profile and both chat caches are current. */
internal data class PreparedProfileDirectChat(
    val item: ChatListItem,
    val revisions: ProfileDirectChatRevisions,
) {
    /** Returns only an open result; a preparation never grants permission to create a conversation. */
    fun currentResolution(currentRevisions: ProfileDirectChatRevisions): NewMessageDirectChatResolution? =
        if (revisions == currentRevisions) {
            NewMessageDirectChatResolution(item = item, createRequired = false)
        } else {
            null
        }
}

/** Confirms a known local match while the user is viewing the profile, before its Message action. */
@Composable
private fun rememberPreparedProfileDirectChat(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    target: String?,
): PreparedProfileDirectChat? {
    val revisions = appState.profileDirectChatRevisions()
    val cachedId =
        remember(owner, target, revisions) {
            target?.let(appState::existingDirectChat)?.id
        }
    var prepared by remember(owner, target, cachedId) { mutableStateOf<PreparedProfileDirectChat?>(null) }
    LaunchedEffect(owner, target, cachedId, revisions) {
        if (target == null || cachedId == null || !owner.canAct()) return@LaunchedEffect
        val item = appState.resolveExistingDirectChat(target).item ?: return@LaunchedEffect
        if (owner.canAct() && item.id == cachedId && revisions == appState.profileDirectChatRevisions()) {
            prepared = PreparedProfileDirectChat(item, revisions)
        }
    }
    return prepared
}
