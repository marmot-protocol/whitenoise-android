package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterQueueOwner
import dev.ipf.whitenoise.android.state.NoticeTier
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.presentGroupChangeStillSendingOutsideChat
import dev.ipf.whitenoise.android.state.profileMembershipController
import dev.ipf.whitenoise.android.state.removeProfileMember
import dev.ipf.whitenoise.android.state.rosterAdmissionOwner
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.GroupAvatarAnimation
import dev.ipf.whitenoise.android.ui.group.GroupMemberMenuAction
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Shares the existing controller's authorization rules, including self, DM and admin-target restrictions. */
internal fun ConversationController.canRemoveProfile(person: String): Boolean {
    val member = members.singleOrNull { it.memberIdHex.equals(person, ignoreCase = true) } ?: return false
    return managementState != null &&
        !isDm &&
        !group.pendingConfirmation &&
        !group.disbanding &&
        !group.isRetired &&
        !isMemberMutationPending(person) &&
        GroupMemberMenuAction.RemoveMember in
        profileSheetAdminActions(
            viewerIsMember = isSelfMember,
            viewerIsAdmin = isSelfAdmin,
            targetIsMember = true,
            targetIsSelf = person.equals(appState.activeAccount?.accountIdHex, ignoreCase = true),
            targetIsAdmin = isAuthoritativeAdmin(member),
        )
}

/** Transient presentation only; every mounted visit permanently owns its callbacks and controllers. */
internal class MembershipVisitState(
    val owner: PersonProfileOwner,
) {
    val authorityReads = Semaphore(4)
    var controllers by mutableStateOf<Map<String, ConversationController>>(emptyMap())
    var retry by mutableIntStateOf(0)
    var failedGroups by mutableStateOf<Set<String>>(emptySet())
    var controllerLoads by mutableStateOf<Map<String, Any>>(emptyMap())
    var retriesByGroup by mutableStateOf<Map<String, Int>>(emptyMap())
    var removingGroupId by mutableStateOf<String?>(null)
    var confirmId by mutableStateOf<String?>(null)
    var confirmRequest by mutableIntStateOf(0)

    /** A failed row retries independently; successful siblings keep their controller and confirmation. */
    fun retryGroup(id: String) {
        retriesByGroup = retriesByGroup + (id to ((retriesByGroup[id] ?: 0) + 1))
    }

    /** The existing Retry action refreshes only unavailable authority plus the parent's membership evidence. */
    fun retryUnavailable() {
        failedGroups.forEach(::retryGroup)
        retry++
    }

    /** Applies the visit and controller's existing destructive-action eligibility together. */
    fun canRemove(
        id: String,
        person: String?,
    ): Boolean = owner.canAct() && person != null && controllers[id]?.canRemoveProfile(person) == true
}

/** Exact confirmed row, acting account reference and viewed person for this visit. */
internal data class MembershipRemovalContext(
    val row: PersonSharedGroupRow,
    val account: String,
    val person: String,
)

/**
 * Transient presentation owners only: authoritative group state and all commits stay in the existing controller.
 * [announcedGroupId] is the chat whose own notices the profile already shows, so this page does not repeat them.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun PersonGroupsMembershipContent(
    appState: WhiteNoiseAppState,
    account: String?,
    personHex: String?,
    personName: String,
    groups: List<ChatListItem>,
    ownerIsCurrent: () -> Boolean,
    onFeedback: (ToastMessage?) -> Unit,
    onMembershipChanged: suspend () -> Unit,
    rows: List<PersonSharedGroupRow>,
    unresolved: Boolean,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onRetry: () -> Unit,
    avatar: @Composable (String) -> ImageBitmap?,
    groupAnimation: @Composable (String) -> GroupAvatarAnimation? = { null },
    announcedGroupId: String? = null,
) {
    val state = rememberMembershipVisit(account, personHex, ownerIsCurrent)
    MembershipControllersEffect(state, appState, account, personHex, groups)
    val labelTemplate = stringResource(R.string.shared_group_remove_person)
    PersonGroupsInCommonContent(
        rows = rows,
        unresolved = unresolved || state.failedGroups.isNotEmpty(),
        onBack = { state.owner.leave(onBack) },
        onOpen = { id -> if (state.owner.canAct()) onOpen(id) },
        onAdd = { state.owner.leave(onAdd) },
        onRetry = {
            if (state.owner.canAct()) {
                state.retryUnavailable()
                onRetry()
            }
        },
        avatar = avatar,
        groupAnimation = groupAnimation,
        appState = appState,
        removeLabel = { labelTemplate.format(personName, it.title) },
        onRemove = { id ->
            if (state.owner.canAct() && state.removingGroupId == null) {
                state.confirmRequest += 1
                state.confirmId = id
            }
        },
        canRemove = { state.canRemove(it, personHex) },
        removingGroupId = state.removingGroupId,
    )
    membershipRemovalContext(state, rows, account, personHex)?.let { context ->
        MembershipRemovalConfirmation(appState, state, context, personName, labelTemplate) {
            val announced = context.row.id == announcedGroupId
            launchMembershipRemoval(
                appState,
                state,
                context,
                groups,
                announced,
                onMembershipChanged,
                onFeedback,
                onRetry,
            )
        }
    }
}

/** Replaces the visit when its account, person or parent eligibility changes; disposed callbacks stay retired. */
@Suppress("FunctionNaming")
@Composable
private fun rememberMembershipVisit(
    account: String?,
    person: String?,
    parentIsCurrent: () -> Boolean,
): MembershipVisitState {
    val currentParentOwner by rememberUpdatedState(parentIsCurrent)
    // Outgoing AnimatedContent is invalidated immediately, and disposal permanently retires old callbacks.
    val current = parentIsCurrent()
    val owner = remember(account, person, current) { PersonProfileOwner { currentParentOwner() } }
    DisposableEffect(owner) { onDispose { owner.dispose() } }
    return remember(owner) { MembershipVisitState(owner) }
}

/**
 * Whether [item] may permit removing a member based on the local group record, avoiding
 * unnecessary controller creation for non-admin, pending, disbanding, or retired groups.
 */
internal fun mayAllowMembershipRemoval(
    item: ChatListItem,
    activeAccountHex: String?,
): Boolean =
    !activeAccountHex.isNullOrBlank() &&
        !item.group.pendingConfirmation &&
        !item.group.disbanding &&
        !item.group.isRetired &&
        item.group.admins.any { it.equals(activeAccountHex, ignoreCase = true) }

/** Each eligible row loads independently; non-admin or terminal groups skip controller instantiation. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun MembershipControllersEffect(
    state: MembershipVisitState,
    appState: WhiteNoiseAppState,
    account: String?,
    person: String?,
    groups: List<ChatListItem>,
) {
    val activeAccountHex =
        appState.accounts.firstOrNull { it.label == account }?.accountIdHex
            ?: appState.activeAccount?.accountIdHex
    groups.forEach { item ->
        if (!mayAllowMembershipRemoval(item, activeAccountHex)) return@forEach
        key(item.group.groupIdHex) {
            MembershipControllerEffect(state, appState, account, person, item)
        }
    }
}

/** Native authority remains per controller; transient successful rows publish before slower siblings finish. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun MembershipControllerEffect(
    state: MembershipVisitState,
    appState: WhiteNoiseAppState,
    account: String?,
    person: String?,
    item: ChatListItem,
) {
    val id = item.group.groupIdHex
    LaunchedEffect(state, item.group, state.retriesByGroup[id]) {
        val loadOwner = Any()
        state.controllerLoads = state.controllerLoads + (id to loadOwner)
        state.controllers = state.controllers - id
        if (state.confirmId == id) state.confirmId = null
        state.failedGroups = state.failedGroups - id
        var loaded: ConversationController? = null
        try {
            if (account != null && person != null && state.owner.canAct()) {
                loaded =
                    runCatchingCancellable {
                        state.authorityReads.withPermit { appState.profileMembershipController(account, item) }
                    }.getOrNull()
                if (state.owner.canAct() && state.controllerLoads[id] === loadOwner) {
                    val controller = loaded
                    if (controller != null) {
                        state.controllers = state.controllers + (id to controller)
                    } else {
                        state.failedGroups = state.failedGroups + id
                    }
                }
            }
            awaitCancellation()
        } finally {
            if (state.controllerLoads[id] === loadOwner) {
                state.controllerLoads = state.controllerLoads - id
                state.controllers = state.controllers - id
                state.failedGroups = state.failedGroups - id
                if (state.confirmId == id) state.confirmId = null
            }
            loaded?.onCleared()
        }
    }
}

/** Keeps destructive confirmation bound to a currently authorized row in this visit. */
private fun membershipRemovalContext(
    state: MembershipVisitState,
    rows: List<PersonSharedGroupRow>,
    account: String?,
    person: String?,
): MembershipRemovalContext? =
    if (account == null || person == null) {
        null
    } else {
        state.confirmId?.let { id ->
            rows
                .singleOrNull { it.id == id }
                ?.takeIf { state.canRemove(id, person) }
                ?.let { MembershipRemovalContext(it, account, person) }
        }
    }

/** Names the exact person, group and resolved acting identity before the existing mutation is admitted. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun MembershipRemovalConfirmation(
    appState: WhiteNoiseAppState,
    state: MembershipVisitState,
    context: MembershipRemovalContext,
    personName: String,
    labelTemplate: String,
    onConfirm: () -> Unit,
) {
    val actingAccountId = appState.accounts.firstOrNull { it.label == context.account }?.accountIdHex ?: context.account
    var showGroupId by remember(context.row.id) { mutableStateOf(false) }
    val request = state.confirmRequest
    ConfirmDialog(
        ownerKey = Triple(state.owner, request, state.controllerLoads[context.row.id]),
        title = labelTemplate.format(personName, context.row.title),
        message =
            stringResource(
                R.string.shared_group_remove_confirmation,
                personName,
                appState.npubForDisplay(context.person),
                context.row.title,
                appState.displayName(actingAccountId),
                appState.npubForDisplay(actingAccountId),
            ),
        identity = {
            TextButton(onClick = { showGroupId = !showGroupId }) {
                Text(stringResource(R.string.group_identifiers))
            }
            if (showGroupId) Text(context.row.id)
        },
        confirmLabel = stringResource(R.string.remove_from_group),
        confirmEnabled = state.removingGroupId == null,
        destructive = true,
        onDismiss = {
            if (state.owner.canAct() &&
                state.confirmRequest == request &&
                state.confirmId == context.row.id
            ) {
                state.confirmId = null
            }
        },
        onConfirm = {
            if (state.confirmRequest == request && state.confirmId == context.row.id) {
                state.confirmId = null
                if (state.removingGroupId == null && state.canRemove(context.row.id, context.person)) {
                    state.removingGroupId = context.row.id
                    onConfirm()
                }
            }
        },
    )
}

/** Accepted native work keeps the app owner while presentation callbacks remain scoped to this visit. */
@Suppress("LongParameterList")
private fun launchMembershipRemoval(
    appState: WhiteNoiseAppState,
    state: MembershipVisitState,
    context: MembershipRemovalContext,
    groups: List<ChatListItem>,
    announced: Boolean,
    onMembershipChanged: suspend () -> Unit,
    onFeedback: (ToastMessage?) -> Unit,
    onRetry: () -> Unit,
) {
    if (!state.owner.canAct() || appState.activeAccountRef != context.account) return
    val previousToast = appState.toast
    val item = groups.singleOrNull { it.group.groupIdHex == context.row.id }?.takeUnless { it.isDm() }
    val controller =
        item?.let {
            ConversationController(appState = appState, initialGroup = it.group, accountRefOverride = context.account)
        }
    val rosterOwner = controller?.rosterAdmissionOwner(R.string.toast_couldnt_remove_member)
    if (controller != null && rosterOwner == null) {
        controller.onCleared()
        if (state.owner.canAct()) {
            state.removingGroupId = null
            onFeedback(personProfileFeedback(previousToast, appState.toast))
        }
        return
    }
    appState.launchMutation {
        var removed = false
        var stillSending = false
        var failureFeedback: ToastMessage? = null
        try {
            removed =
                performMembershipRemoval(state.owner, controller, rosterOwner, context, { stillSending = true }) {
                    failureFeedback = it
                }
        } finally {
            controller?.onCleared()
            if (removed && announced && state.owner.canAct()) {
                appState.presentConversationTransient(context.account, context.row.id, R.string.toast_member_removed)
            }
            if (!removed && state.owner.canAct()) state.retryGroup(context.row.id)
            completeMembershipRemoval(
                appState,
                state,
                removed,
                previousToast,
                onMembershipChanged,
                onFeedback,
                onRetry,
                stillSending,
                announced,
                failureFeedback,
            )
        }
    }
}

/** Re-reads authority under the group lock after admission and distinguishes unavailable evidence from roster drift. */
@Suppress("LongParameterList")
private suspend fun performMembershipRemoval(
    owner: PersonProfileOwner,
    controller: ConversationController?,
    rosterOwner: GroupRosterQueueOwner?,
    context: MembershipRemovalContext,
    onStillSending: () -> Unit,
    onFailure: (ToastMessage) -> Unit,
): Boolean {
    if (controller == null || rosterOwner == null) {
        if (owner.canAct()) {
            onFailure(
                ToastMessage(
                    AppText.Resource(R.string.toast_couldnt_remove_member),
                    AppText.Resource(R.string.person_group_memberships_unavailable),
                ),
            )
        }
        return false
    }
    return controller.removeProfileMember(
        owner = rosterOwner,
        memberIdHex = context.person,
        unavailableDetail = R.string.person_group_memberships_unavailable,
        rosterChangedDetail = R.string.toast_group_roster_changed,
        profileFeedback =
            dev.ipf.whitenoise.android.state.ProfileRemovalFeedback(
                isVisitActive = owner::canAct,
                onFailure = onFailure,
                onStillSending = onStillSending,
            ),
    )
}

/**
 * Refreshes authoritative parent state after success while feedback remains owned by the active visit. A removal that
 * is [stillSending] has left this device's roster too, so the parent reads it again. The group's own notice says how
 * either one ended, and this page repeats it unless the profile around it has [announced] that notice already.
 */
@Suppress("LongParameterList")
internal suspend fun completeMembershipRemoval(
    appState: WhiteNoiseAppState,
    state: MembershipVisitState,
    removed: Boolean,
    previousToast: ToastMessage?,
    onMembershipChanged: suspend () -> Unit,
    onFeedback: (ToastMessage?) -> Unit,
    onRetry: () -> Unit,
    stillSending: Boolean = false,
    announced: Boolean = false,
    failureFeedback: ToastMessage? = null,
) {
    val changed = removed || stillSending
    val failure = (failureFeedback ?: personProfileFeedback(previousToast, appState.toast)).takeUnless { changed }
    // The parent profile owns its account-wide refresh even after this child visit has retired.
    try {
        if (changed) onMembershipChanged()
    } finally {
        if (state.owner.canAct()) state.removingGroupId = null
    }
    if (state.owner.canAct()) {
        val feedback =
            if (removed && !announced) {
                ToastMessage(AppText.Resource(R.string.toast_member_removed), tier = NoticeTier.Confirmation)
            } else {
                failure
            }
        onFeedback(feedback)
        if (stillSending && !announced) appState.presentGroupChangeStillSendingOutsideChat()
        state.retry++
        onRetry()
    }
}
