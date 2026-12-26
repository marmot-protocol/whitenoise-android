package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.BlockListMirror
import dev.ipf.whitenoise.android.state.BlockOutcome
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.dmPeerAccount
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.isUserBlocked
import dev.ipf.whitenoise.android.state.setUserBlocked
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.conversationComposerGate
import dev.ipf.whitenoise.android.ui.settings.blockOutcomeMessage

/** Shared by shell ownership and the rendered bottom bar; never authorizes message delivery. */
internal fun conversationControllerComposerGate(
    controller: ConversationController,
    notificationOpenRequestId: Long,
): ComposerGate =
    conversationComposerGate(
        pendingInvite = controller.group.pendingConfirmation,
        inviteAcceptanceResolutionPending = controller.inviteAcceptanceResolutionPending,
        membersVerified = controller.membersVerified,
        isSelfMember = controller.isSelfMember,
        seededSelfMember = controller.seededSelfMember,
        seededMembershipKnown = controller.seededMembershipKnown,
        assumeMemberUntilVerified = notificationOpenRequestId != 0L,
        unrecoverable = controller.group.unrecoverable,
        disbanding = controller.group.disbanding,
        disbanded = controller.group.isRetired,
        leaveBlocked = controller.showsBlockedLeave,
    )

/** Blocking replaces only an otherwise usable direct-message composer. */
internal fun blockedDmComposerGate(
    membershipGate: ComposerGate,
    directPeerAccount: String?,
    blocked: Boolean?,
): ComposerGate =
    if (membershipGate == ComposerGate.COMPOSER && directPeerAccount != null && blocked == true) {
        ComposerGate.BLOCKED
    } else {
        membershipGate
    }

/**
 * Whether the composer [gate] shows is final: the member list is verified and, in a direct chat, whether the peer is
 * blocked is known. Before that the composer may be a placeholder that a notice replaces as soon as a check lands,
 * which is not a change the person saw happen.
 */
internal fun composerSettled(
    gate: ComposerGate,
    membersVerified: Boolean,
    directChat: Boolean,
    blocked: Boolean?,
): Boolean = gate == ComposerGate.COMPOSER && membersVerified && (!directChat || blocked != null)

/** Read the live account-scoped mirror without treating a missing snapshot as unblocked. */
internal fun blockedDmFromMirror(
    controller: ConversationController,
    mirror: BlockListMirror,
): Boolean? {
    val account = controller.boundAccountRef
    val peer = controller.dmPeerAccount
    val mirrorReady = mirror.accountRef == account && mirror.revision != null
    return if (account != null && peer != null && mirrorReady) {
        mirror.isBlocked(peer)
    } else {
        null
    }
}

/**
 * What the bottom bar shows for [gate]. The first composer waits for the chat's opening agent reads, so it shows each
 * agent's exact model at once (#6004). The wait changes only the bar, so message actions keep following [gate].
 */
internal fun ConversationController.shownComposerGate(gate: ComposerGate): ComposerGate =
    if (gate == ComposerGate.COMPOSER && agentTimeline.sessionReads.opening) ComposerGate.PENDING else gate

/** Reads the same transient state as ConversationScreen before either control surface is composed. */
internal fun ConversationSurfaceState.hasVisibleComposer(
    controller: ConversationController,
    notificationOpenRequestId: Long,
    blockMirror: BlockListMirror,
): Boolean =
    !showDetails.value &&
        !showComposerSettings.value &&
        !searchOpen.value &&
        !hasSelectedMessages &&
        !initialTimelineBackfillNoProgress.value &&
        !(controller.error != null && controller.timeline.none(controller::isVisibleConversationRow)) &&
        controller.shownComposerGate(
            blockedDmComposerGate(
                membershipGate = conversationControllerComposerGate(controller, notificationOpenRequestId),
                directPeerAccount = controller.dmPeerAccount,
                blocked = blockedDmFromMirror(controller, blockMirror),
            ),
        ) == ComposerGate.COMPOSER

/** The bottom bar's composer gate, whether its composer is [settled] and the blocked-DM action. */
internal class ConversationComposerPresentation(
    val gate: ComposerGate,
    /** Whether the composer is past its membership and block checks, see [composerSettled]. */
    val settled: Boolean,
    val unblockInFlight: State<Boolean>,
    val unblock: () -> Unit,
)

/** Keeps the blocked-DM presentation scoped to the current conversation and runtime. */
@Composable
internal fun rememberConversationComposerPresentation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    conversationAccountRef: String?,
    notificationOpenRequestId: Long,
): ConversationComposerPresentation {
    val dmPeerAccount = controller.dmPeerAccount
    val blockMirror = appState.runtimeMirrors.blocks
    val dmBlocked =
        remember(controller, conversationAccountRef, dmPeerAccount, appState.runtimeGeneration) {
            mutableStateOf(blockedDmFromMirror(controller, blockMirror))
        }
    val blockedDmUnblockInFlight =
        remember(controller, conversationAccountRef, dmPeerAccount, appState.runtimeGeneration) {
            mutableStateOf(false)
        }

    /** Reloads whether the direct-message peer is blocked for the current account and runtime. */
    @Composable
    fun dmBlockStateEffect() {
        LaunchedEffect(
            controller,
            conversationAccountRef,
            dmPeerAccount,
            appState.runtimeGeneration,
            blockMirror.revision,
            blockMirror.available,
        ) {
            dmBlocked.value =
                if (conversationAccountRef != null && dmPeerAccount != null) {
                    appState.isUserBlocked(conversationAccountRef, dmPeerAccount)
                } else {
                    null
                }
        }
    }
    dmBlockStateEffect()
    val composerGate =
        blockedDmComposerGate(
            membershipGate = conversationControllerComposerGate(controller, notificationOpenRequestId),
            directPeerAccount = dmPeerAccount,
            blocked = dmBlocked.value,
        )

    val settled = composerSettled(composerGate, controller.membersVerified, controller.isDm, dmBlocked.value)

    // One instance per gate and owner keeps the composer input that carries it equal across incoming messages.
    return remember(composerGate, settled, dmBlocked, blockedDmUnblockInFlight, conversationAccountRef, dmPeerAccount) {
        ConversationComposerPresentation(composerGate, settled, blockedDmUnblockInFlight) {
            val account = conversationAccountRef
            val peer = dmPeerAccount
            val canUnblock = !blockedDmUnblockInFlight.value && composerGate == ComposerGate.BLOCKED
            if (account != null && peer != null && canUnblock) {
                appState.unblockBlockedDm(controller, account, peer, dmBlocked, blockedDmUnblockInFlight)
            }
        }
    }
}

/** Commits an unblock for the current account and peer, ignoring a later route's result. */
private fun WhiteNoiseAppState.unblockBlockedDm(
    controller: ConversationController,
    account: String,
    peer: String,
    dmBlocked: MutableState<Boolean?>,
    blockedDmUnblockInFlight: MutableState<Boolean>,
) {
    val generation = runtimeGeneration
    blockedDmUnblockInFlight.value = true
    launchMutation {
        try {
            val outcome = setUserBlocked(account, peer, blocked = false)
            if (
                controller.boundAccountRef == account &&
                controller.dmPeerAccount == peer &&
                runtimeGeneration == generation
            ) {
                if (outcome == BlockOutcome.Confirmed) {
                    dmBlocked.value = false
                } else {
                    blockOutcomeMessage(outcome)?.let(this::present)
                }
            }
        } finally {
            if (
                controller.boundAccountRef == account &&
                controller.dmPeerAccount == peer &&
                runtimeGeneration == generation
            ) {
                blockedDmUnblockInFlight.value = false
            }
        }
    }
}
