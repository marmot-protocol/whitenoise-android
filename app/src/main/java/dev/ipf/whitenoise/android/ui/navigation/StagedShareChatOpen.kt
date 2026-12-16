package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.resolveShareDirectGroupId
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListActionOwner
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isEligibleForwardTarget
import dev.ipf.whitenoise.android.state.isForwardTargetDmPeerBlocked
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.loadAccountWideForwardTargets
import dev.ipf.whitenoise.android.state.projectPresentedRow
import dev.ipf.whitenoise.android.state.resolveChatListActionRow
import dev.ipf.whitenoise.android.state.resolveForwardTargetMembers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val STAGED_SHARE_LOOKUP_MILLIS = 5_000L

/** Resolves a visible Direct Share only from the active account's eligible forward targets. */
internal fun MainShellStateHolder.resolveVisibleShareDirectGroupId(
    activeAccountRef: String?,
    runtimeGeneration: Int,
): String? {
    val request = visibleShareRequest
    return if (request == null || request.shortcutId.isNullOrBlank() || activeAccountRef == null) {
        null
    } else {
        val eligibleGroupIds = eligibleShareTargetGroupIds(activeAccountRef, runtimeGeneration)
        if (eligibleGroupIds.isEmpty()) {
            null
        } else {
            resolveShareDirectGroupId(request, activeAccountRef, eligibleGroupIds)
        }
    }
}

/** Returns whether every group in [groupIds] is currently an eligible inbound share target. */
internal fun MainShellStateHolder.areEligibleShareTargets(
    activeAccountRef: String?,
    runtimeGeneration: Int,
    groupIds: List<String>,
): Boolean =
    groupIds.isNotEmpty() &&
        eligibleShareTargetGroupIds(activeAccountRef, runtimeGeneration).let { eligible ->
            groupIds.all { it in eligible }
        }

private fun MainShellStateHolder.eligibleShareTargetGroupIds(
    activeAccountRef: String?,
    runtimeGeneration: Int,
): Set<String> {
    val controller = retainedChatsController(activeAccountRef, runtimeGeneration) ?: return emptySet()
    // Observe revision so Compose recomposes when row eligibility changes in place.
    controller.forwardTargetsRevision
    return controller.forwardTargets().mapTo(mutableSetOf()) { it.group.groupIdHex }
}

/** Both picker paths leave one navigation-only handoff. A failed open never repeats staging. */
internal fun MainShellStateHolder.openAfterStagedShare(
    appState: WhiteNoiseAppState,
    id: String,
    accountRef: String,
    groupIds: List<String>,
) {
    val account = appState.accounts.firstOrNull { it.label == accountRef }
    if (account == null) {
        appState.present(R.string.toast_notification_account_unavailable)
        return
    }
    val pending =
        PendingStagedShareOpen(
            requestId = id,
            accountRef = accountRef,
            groupIdHex = groupIds.first(),
            otherChatCount = groupIds.size - 1,
            accountIdHex = account.accountIdHex,
            runtimeGeneration = appState.runtimeGeneration,
        )
    pendingStagedShareOpen = pending
    if (accountRef != appState.activeAccountRef) {
        appState.launchMutation {
            // A newer share retires this open; its delayed switch must then not change the account (#3698).
            appState.setActiveAccount(
                accountRef,
                shouldActivate = { pendingStagedShareOpen === pending && pending.isCurrentFor(appState) },
            )
            if (appState.activeAccountRef != accountRef && pendingStagedShareOpen === pending) {
                pendingStagedShareOpen = null
            }
        }
    }
}

/**
 * Presents conversation unavailability when an explicit picker selection loses eligibility while
 * [accountRef] remains signed in, or account unavailability when the account itself is gone.
 */
internal fun WhiteNoiseAppState.presentExplicitShareRejection(
    accountRef: String,
    targetsEligible: (() -> Boolean)?,
) {
    val accountAvailable = accounts.any { it.label == accountRef && it.isSignedInSigningAccount() }
    val toast =
        if (accountAvailable && targetsEligible?.invoke() != true) {
            R.string.toast_notification_conversation_unavailable
        } else {
            R.string.toast_notification_account_unavailable
        }
    present(toast)
}

/**
 * Builds a live eligibility predicate for explicit picker selections on [accountRef], checking
 * retained chats against [ChatsController.forwardTargets] and off-window chats against the
 * account-wide forward-target snapshot so eligible off-window conversations remain shareable.
 */
internal suspend fun ChatsController.explicitShareTargetEligibility(
    accountRef: String,
    groupIds: List<String>,
): (() -> Boolean)? {
    if (groupIds.isEmpty()) return null
    val check: () -> Boolean =
        if (boundAccountRef != accountRef) {
            { true }
        } else {
            val offWindowIds = groupIds.filterNot(::containsGroup)
            val accountWide = if (offWindowIds.isEmpty()) null else loadAccountWideForwardTargets()
            buildExplicitShareTargetCheck(accountRef, groupIds, accountWide)
        }
    return check.takeIf { it() }
}

/** Returns a predicate re-evaluating [groupIds] against retained and [accountWide] forward targets. */
private fun ChatsController.buildExplicitShareTargetCheck(
    accountRef: String,
    groupIds: List<String>,
    accountWide: AccountWideForwardTargets?,
): () -> Boolean =
    {
        if (boundAccountRef != accountRef) {
            false
        } else {
            val retainedEligible = forwardTargets().mapTo(hashSetOf()) { it.group.groupIdHex }
            val accountWideEligible =
                accountWide
                    ?.takeIf { it.hasCurrentMembership }
                    ?.items()
                    ?.mapTo(hashSetOf()) { it.group.groupIdHex }
                    .orEmpty()
            groupIds.all { id ->
                if (containsGroup(id)) id in retainedEligible else id in accountWideEligible
            }
        }
    }

/** A shortcut can open only a target still eligible in the retained projection. */
internal fun ChatsController.retainedShareTarget(groupIdHex: String): ChatListItem? =
    forwardTargets().firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }

/** The live window wins, including rows that became ineligible during a keyed MDK read. */
internal suspend fun ChatsController.stagedShareTarget(
    groupIdHex: String,
    isCurrent: () -> Boolean,
): StagedShareTarget? {
    val owner = captureChatListActionOwner(isCurrent) ?: return null

    return StagedShareLookup(this, owner, groupIdHex).resolve()
}

/** One owner across the keyed row read, the first block snapshot and any retry. */
private class StagedShareLookup(
    private val chats: ChatsController,
    private val owner: ChatListActionOwner,
    private val groupIdHex: String,
) {
    private val blocks = chats.appState.runtimeMirrors.blocks

    /** The matching account has returned a block list or reported that it is unavailable. */
    private fun listSettled() = blocks.accountRef == owner.accountRef && (blocks.revision != null || !blocks.available)

    /** Waits for the first block snapshot before returning a live destination to the UI. */
    suspend fun resolve(): StagedShareTarget? {
        val target = readCurrentTarget()
        if (target.currentRow()?.isDm() != true || listSettled()) return target
        snapshotFlow { listSettled() }.first { it }
        return if (chats.chatListActionIsCurrent(owner)) readCurrentTarget() else null
    }

    /** Retries one keyed read if the loaded window changed while the same request owned navigation. */
    private suspend fun readCurrentTarget(): StagedShareTarget {
        val revision = chats.materializedGroupsRevision
        val first = readTarget()
        val windowChanged = revision != chats.materializedGroupsRevision && first.currentRow() == null
        return if (windowChanged && chats.chatListActionIsCurrent(owner)) readTarget() else first
    }

    /** Keep the keyed fallback only while its window revision is current. Prefer any live row, even a removal. */
    private suspend fun readTarget(): StagedShareTarget =
        with(chats) {
            val revision = materializedGroupsRevision
            val presented = if (containsGroup(groupIdHex)) null else resolveChatListActionRow(groupIdHex, owner)
            if (presented != null && projectPresentedRow(presented).isDm()) {
                resolveForwardTargetMembers(listOf(presented), awaitInFlight = true)
            }
            StagedShareTarget(this) {
                when {
                    !chatListActionIsCurrent(owner) -> null
                    containsGroup(groupIdHex) -> chatItemForGroup(groupIdHex)
                    presented == null || revision != materializedGroupsRevision -> null
                    else -> projectPresentedRow(presented)
                }
            }
        }
}

/** Resolve membership and DM block state on the same UI turn as navigation, after the lookup resumes. */
internal class StagedShareTarget(
    private val chats: ChatsController,
    val currentRow: () -> ChatListItem?,
) {
    /** Reject a row or peer that became ineligible while the lookup result was queued. */
    fun eligibleRow(): ChatListItem? =
        currentRow()?.takeIf { item ->
            isEligibleForwardTarget(item, chats.boundAccountIdHex(), chats.isForwardTargetDmPeerBlocked(item))
        }
}

/** Consumes the matching handoff once its account's chat list is ready. */
@Suppress("FunctionNaming")
@Composable
internal fun StagedShareOpenEffect(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    shellStateHolder: MainShellStateHolder,
    openChatForShare: (ChatListItem) -> Unit,
) {
    var pendingStagedShareOpen by shellStateHolder::pendingStagedShareOpen
    val pending = pendingStagedShareOpen ?: return
    LaunchedEffect(
        pending,
        appState.activeAccountRef,
        appState.runtimeGeneration,
        appState.accounts,
        chatsController,
        chatsController.boundAccountRef,
        chatsController.isLoading,
    ) {
        if (pendingStagedShareOpen !== pending) return@LaunchedEffect
        if (!pending.isCurrentFor(appState)) {
            pendingStagedShareOpen = null
            if (pending.isFresh() && pending.runtimeGeneration == appState.runtimeGeneration) {
                appState.present(R.string.toast_notification_account_unavailable)
            }
            return@LaunchedEffect
        }
        if (appState.activeAccountRef != pending.accountRef) return@LaunchedEffect
        if (chatsController.boundAccountRef != pending.accountRef || chatsController.isLoading) return@LaunchedEffect
        // A slow native read may finish after cancellation. Bound the wait for its result on the UI.
        val lookup =
            async {
                chatsController.stagedShareTarget(pending.groupIdHex) {
                    pendingStagedShareOpen === pending && pending.isCurrentFor(appState)
                }
            }
        val target =
            try {
                withTimeoutOrNull(STAGED_SHARE_LOOKUP_MILLIS) { lookup.await() }
            } finally {
                lookup.cancel()
                // Leaving this account while the read suspends must not replay the open on a later switch back.
                if (appState.activeAccountRef != pending.accountRef && pendingStagedShareOpen === pending) {
                    pendingStagedShareOpen = null
                }
            }
        if (pendingStagedShareOpen !== pending) return@LaunchedEffect
        val item = target?.eligibleRow()
        pendingStagedShareOpen = null
        if (!pending.isCurrentFor(appState)) return@LaunchedEffect
        appState.finishStagedShareOpen(item, pending.otherChatCount, openChatForShare)
    }
}

/** Navigation and feedback for an already committed draft, including a retained Direct Share shortcut. */
internal fun WhiteNoiseAppState.finishStagedShareOpen(
    item: ChatListItem?,
    otherChatCount: Int,
    openChatForShare: (ChatListItem) -> Unit,
) {
    if (item == null) {
        present(R.string.toast_notification_conversation_unavailable)
        return
    }
    openChatForShare(item)
    if (otherChatCount > 0) {
        presentTransient(AppText.Plural(R.plurals.toast_share_staged_other_chats, otherChatCount))
    }
}
