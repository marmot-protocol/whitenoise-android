@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MemberMutePreferences
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.avatarColorSeed
import dev.ipf.whitenoise.android.state.isRosterTargetBusy
import dev.ipf.whitenoise.android.state.memberMutePreferences
import dev.ipf.whitenoise.android.state.removeMember
import dev.ipf.whitenoise.android.state.setMemberAdmin
import dev.ipf.whitenoise.android.state.setMemberMutedInGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMembersReviewDialog
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.group.GroupMemberMenuAction
import dev.ipf.whitenoise.android.ui.group.groupMemberMenuActions
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Group admin actions the viewer may take on this profile's member; empty when the target is not a member. */
internal fun profileSheetAdminActions(
    viewerIsMember: Boolean,
    viewerIsAdmin: Boolean,
    targetIsMember: Boolean,
    targetIsSelf: Boolean,
    targetIsAdmin: Boolean,
): List<GroupMemberMenuAction> {
    if (!targetIsMember) return emptyList()
    return groupMemberMenuActions(
        viewerIsMember = viewerIsMember,
        viewerIsAdmin = viewerIsAdmin,
        targetIsSelf = targetIsSelf,
        targetIsAdmin = targetIsAdmin,
    ).filter { it != GroupMemberMenuAction.StepDownAsAdmin }
}

/** Test tag for the profile sheet row that runs [action]. */
internal fun adminActionRowTag(action: GroupMemberMenuAction): String = "profile-admin-action-${action.name}"

internal const val PROFILE_SHEET_ADMIN_ACTIONS_TAG = "profile-sheet-admin-actions"

/**
 * Starts [mutation] for [action] unless another one is running, and clears the pending action when it ends.
 * Returns false when a mutation was already in flight.
 */
internal fun runProfileSheetAdminMutation(
    action: GroupMemberMenuAction,
    isBusy: () -> Boolean,
    onPendingActionChange: (GroupMemberMenuAction?) -> Unit,
    clearLastMutationError: () -> Unit,
    launchMutation: (suspend () -> Unit) -> Unit,
    mutation: suspend () -> Unit,
): Boolean {
    if (isBusy()) return false
    onPendingActionChange(action)
    clearLastMutationError()
    launchMutation {
        try {
            mutation()
        } finally {
            onPendingActionChange(null)
        }
    }
    return true
}

/**
 * The group-scoped half of a member profile: a labelled Group actions section combining per-member mute
 * with admin moderation rows (promote, demote, remove) in one cohesive block.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ProfileSheetAdminActionRows(
    actions: List<GroupMemberMenuAction>,
    pendingAction: GroupMemberMenuAction?,
    busy: Boolean,
    onGrantAdmin: () -> Unit,
    onRevokeAdmin: () -> Unit,
    onRemoveMember: () -> Unit,
    memberMute: ProfileMemberMuteRowState? = null,
    onMemberMute: () -> Unit = {},
) {
    val nonDestructive = actions.filter { it != GroupMemberMenuAction.RemoveMember }
    val showRemove = GroupMemberMenuAction.RemoveMember in actions
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = WhiteNoiseSpacing.FormField)
            .testTag(PROFILE_SHEET_ADMIN_ACTIONS_TAG),
    ) {
        if (memberMute != null || nonDestructive.isNotEmpty()) {
            SettingsGroup {
                if (memberMute != null) profileMemberMuteRow(memberMute, onMemberMute)
                nonDestructive.forEach { action ->
                    val spec =
                        when (action) {
                            GroupMemberMenuAction.GrantAdmin ->
                                Triple(R.string.make_admin, R.drawable.ic_admin_panel_settings, onGrantAdmin)
                            GroupMemberMenuAction.RevokeAdmin ->
                                Triple(R.string.remove_admin, R.drawable.ic_person, onRevokeAdmin)
                            GroupMemberMenuAction.RemoveMember, GroupMemberMenuAction.StepDownAsAdmin -> null
                        } ?: return@forEach
                    row(action.name) { rowContext ->
                        ProfileSheetAdminActionRow(
                            context = rowContext,
                            action = action,
                            title = stringResource(spec.first),
                            icon = spec.second,
                            inProgress = pendingAction == action,
                            enabled = !busy,
                            onClick = spec.third,
                        )
                    }
                }
            }
        }
        if (showRemove) {
            SettingsGroup(
                modifier =
                    if (memberMute != null || nonDestructive.isNotEmpty()) {
                        Modifier.padding(top = WhiteNoiseSpacing.Related)
                    } else {
                        Modifier
                    },
            ) {
                row(GroupMemberMenuAction.RemoveMember.name) { rowContext ->
                    ProfileSheetAdminActionRow(
                        context = rowContext,
                        action = GroupMemberMenuAction.RemoveMember,
                        title = stringResource(R.string.remove_from_group),
                        icon = R.drawable.ic_person_remove,
                        inProgress = pendingAction == GroupMemberMenuAction.RemoveMember,
                        enabled = !busy,
                        destructive = true,
                        onClick = onRemoveMember,
                    )
                }
            }
        }
    }
}

internal fun SettingsGroupScope.profileMemberMuteRow(
    memberMute: ProfileMemberMuteRowState,
    onMemberMute: () -> Unit,
) {
    row("member_mute") { rowContext ->
        SettingsAction(
            context = rowContext,
            title =
                stringResource(
                    if (memberMute.muted) R.string.profile_unmute_in_group else R.string.profile_mute_in_group,
                ),
            subtitle =
                stringResource(
                    if (memberMute.muted) {
                        R.string.profile_muted_in_group_subtitle
                    } else {
                        R.string.profile_mute_in_group_subtitle
                    },
                ),
            onClick = onMemberMute,
            enabled = memberMute.enabled,
            leading = { SettingsLeadingIcon(R.drawable.ic_notifications_off) },
            modifier = Modifier.testTag(PROFILE_MEMBER_MUTE_ACTION_TAG),
        )
    }
}

/**
 * One moderation row. A running mutation swaps the leading glyph for a same-sized indicator, so the
 * row that owns the work says so without the block changing height or the label moving.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun ProfileSheetAdminActionRow(
    context: SettingsRowContext,
    action: GroupMemberMenuAction,
    title: String,
    @DrawableRes icon: Int,
    inProgress: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    SettingsAction(
        context = context,
        title = title,
        onClick = onClick,
        modifier = Modifier.testTag(adminActionRowTag(action)),
        enabled = enabled,
        destructive = destructive,
        leading = {
            if (inProgress) {
                CircularProgressIndicator(Modifier.size(ProfileAdminGlyphSize))
            } else {
                SettingsLeadingIcon(icon)
            }
        },
    )
}

/** Moderation glyph box; the busy indicator matches the icon so the row never reflows. */
private val ProfileAdminGlyphSize = 24.dp

/** Keeps pre-mutation admin status stable while a grant or revoke action is pending. */
internal fun stableAdminActionTargetIsAdmin(
    authoritativeAdmin: Boolean,
    pendingAction: GroupMemberMenuAction?,
): Boolean =
    when (pendingAction) {
        GroupMemberMenuAction.GrantAdmin -> false
        GroupMemberMenuAction.RevokeAdmin -> true
        else -> authoritativeAdmin
    }

private data class ProfileMemberMuteControl(
    val row: ProfileMemberMuteRowState?,
    val onToggle: () -> Unit,
)

/** Resolves per-member mute visibility and toggle wiring for the in-group profile sheet. */
@Composable
@Suppress("LongParameterList")
private fun rememberProfileMemberMuteControl(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    targetHex: String,
    targetIsSelf: Boolean,
    targetMemberPresent: Boolean,
    isCurrent: () -> Boolean,
): ProfileMemberMuteControl {
    val memberMuteAccountRef = controller.boundAccountRef ?: appState.activeAccountRef
    val memberMuteGroupIdHex = controller.takeUnless { it.isDm }?.group?.groupIdHex
    val mutedMemberKeys by appState.memberMutePreferences.state.collectAsState()
    val memberMuteKey =
        remember(memberMuteAccountRef, memberMuteGroupIdHex, targetHex, targetIsSelf) {
            MemberMutePreferences.memberKeyOrNull(
                accountRef = memberMuteAccountRef,
                groupIdHex = memberMuteGroupIdHex,
                senderIdHex = targetHex.takeUnless { targetIsSelf },
            )
        }
    val memberMute =
        memberMuteKey
            ?.takeIf { key ->
                !controller.membersVerified ||
                    (targetMemberPresent && controller.isSelfMember) ||
                    key in mutedMemberKeys
            }?.let { ProfileMemberMuteRowState(muted = it in mutedMemberKeys, enabled = isCurrent()) }
    return ProfileMemberMuteControl(
        row = memberMute,
        onToggle = {
            if (isCurrent() && memberMuteKey != null) {
                appState.setMemberMutedInGroup(
                    accountRef = memberMuteAccountRef,
                    groupIdHex = memberMuteGroupIdHex,
                    memberIdHex = targetHex,
                    muted = memberMuteKey !in mutedMemberKeys,
                )
            }
        },
    )
}

/**
 * Group-admin moderation block shown inside the in-conversation profile sheet
 * (issue #635). Resolves the viewed user's member record in [controller] by a
 * case-insensitive hex match (consistent with the rest of the file), then asks
 * [profileSheetAdminActions] which actions are in scope — the same rules and
 * engine calls the Group Info members list uses (#444). Renders nothing when
 * scope fails (viewer not an admin member, viewed user is self or not a member
 * of this group), so the sheet is unchanged for those cases.
 *
 * Mutations run through [WhiteNoiseAppState.launchMutation] (process-lifetime
 * scope) — the same approach as GroupDetailsScreen's local runGroupMutation — so
 * the MLS commit + Nostr publish and the controller's own refreshMembers/toast
 * finish even if the sheet dismisses mid-flight. The locally pending action plus
 * the controller's [ConversationController.mutationInFlight] disable the buttons;
 * only the locally started action shows an in-row spinner.
 */
@Composable
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod")
internal fun ProfileSheetAdminActions(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    targetHex: String,
    isCurrent: () -> Boolean = { true },
    onFeedback: (ToastMessage?) -> Unit = {},
) {
    // Keep the initiated action stable until its coroutine completes. Detailed
    // MDK state can land one frame before the local pending flag clears.
    var pendingAction by remember(controller, targetHex) { mutableStateOf<GroupMemberMenuAction?>(null) }
    var confirmRemove by remember(controller, targetHex) { mutableStateOf(false) }
    var confirmRoleChange by remember(controller, targetHex) { mutableStateOf<GroupMemberMenuAction?>(null) }
    val activeAccountHex = appState.activeAccount?.accountIdHex
    val targetMember =
        remember(controller.presentedMembers, targetHex) {
            controller.presentedMembers.firstOrNull { it.memberIdHex.equals(targetHex, ignoreCase = true) }
        }
    val targetIsSelf =
        targetMember?.let { GroupProjector.isActiveAccountMember(it, activeAccountHex) }
            ?: (activeAccountHex?.equals(targetHex, ignoreCase = true) == true)
    val memberMuteControl =
        rememberProfileMemberMuteControl(
            controller = controller,
            appState = appState,
            targetHex = targetHex,
            targetIsSelf = targetIsSelf,
            targetMemberPresent = targetMember != null,
            isCurrent = isCurrent,
        )
    // Keep the action label stable while the optimistic badge changes. The row
    // remains disabled until MDK reconciles, then switches to the inverse action.
    val targetWasAuthoritativelyAdmin = targetMember?.let { controller.isAuthoritativeAdmin(it) } == true
    val actionTargetIsAdmin = stableAdminActionTargetIsAdmin(targetWasAuthoritativelyAdmin, pendingAction)
    val actions =
        profileSheetAdminActions(
            viewerIsMember = controller.isSelfMember,
            viewerIsAdmin = controller.isSelfAdmin,
            targetIsMember = targetMember != null,
            targetIsSelf = targetIsSelf,
            targetIsAdmin = actionTargetIsAdmin,
        )
    if (actions.isEmpty() && memberMuteControl.row == null) return

    // The action-scoped local state both disables immediately and identifies the
    // row that owns progress. mutationInFlight only disables for work started
    // elsewhere; it must not assign that work to a row in this sheet.
    val busy = !isCurrent() || pendingAction != null || controller.isRosterTargetBusy(targetHex)

    /** Runs a member menu mutation under the shared lock. */
    fun runMutation(
        action: GroupMemberMenuAction,
        mutation: suspend () -> Unit,
    ) {
        if (!isCurrent()) return
        runProfileSheetAdminMutation(
            action = action,
            isBusy = { pendingAction != null || controller.isRosterTargetBusy(targetHex) },
            onPendingActionChange = { pendingAction = it },
            clearLastMutationError = controller::clearLastMutationError,
            launchMutation = appState::launchMutation,
            mutation = {
                if (isCurrent()) {
                    val previousToast = appState.toast
                    mutation()
                    if (isCurrent()) onFeedback(personProfileFeedback(previousToast, appState.toast))
                }
            },
        )
    }

    ProfileSheetAdminActionRows(
        actions = actions,
        pendingAction = pendingAction,
        busy = busy,
        onGrantAdmin = { if (isCurrent()) confirmRoleChange = GroupMemberMenuAction.GrantAdmin },
        onRevokeAdmin = { if (isCurrent()) confirmRoleChange = GroupMemberMenuAction.RevokeAdmin },
        onRemoveMember = { if (isCurrent()) confirmRemove = true },
        memberMute = memberMuteControl.row,
        onMemberMute = memberMuteControl.onToggle,
    )
    if (targetMember == null || actions.isEmpty()) return
    ProfileSheetModerationDialogs(
        controller = controller,
        appState = appState,
        targetHex = targetHex,
        targetMember = targetMember,
        busy = busy,
        confirmRoleChange = confirmRoleChange,
        confirmRemove = confirmRemove,
        onDismissRoleChange = { confirmRoleChange = null },
        onConfirmRoleChange = { roleChange ->
            confirmRoleChange = null
            runMutation(roleChange) {
                controller.setMemberAdmin(targetMember, admin = roleChange == GroupMemberMenuAction.GrantAdmin)
            }
        },
        onDismissRemove = { confirmRemove = false },
        onConfirmRemove = {
            confirmRemove = false
            runMutation(GroupMemberMenuAction.RemoveMember) { controller.removeMember(targetMember) }
        },
    )
}

/** Shows the confirmation for the moderation action that is waiting for an answer. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun ProfileSheetModerationDialogs(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    targetHex: String,
    targetMember: dev.ipf.marmotkit.AppGroupMemberRecordFfi,
    busy: Boolean,
    confirmRoleChange: GroupMemberMenuAction?,
    confirmRemove: Boolean,
    onDismissRoleChange: () -> Unit,
    onConfirmRoleChange: (GroupMemberMenuAction) -> Unit,
    onDismissRemove: () -> Unit,
    onConfirmRemove: () -> Unit,
) {
    val groupAvatar = rememberConversationGroupAvatar(appState, controller)
    val reviewGroup =
        MemberReviewGroup(
            controller.group.groupIdHex,
            controller.title(rememberGroupTitleCopy()),
            groupAvatar.pictureUrl,
            groupAvatar.image,
            groupAnimation = groupAvatar.groupAnimation,
            colorSeed = controller.avatarColorSeed,
            permission = groupAvatar.permission,
        )
    val reviewMember =
        RecipientSearch.Candidate(
            targetHex,
            controller.memberDisplayName(targetMember),
            appState.npubForDisplay(targetHex),
        )
    confirmRoleChange?.let { roleChange ->
        val promoting = roleChange == GroupMemberMenuAction.GrantAdmin
        ProfileSheetModerationConfirmDialog(
            appState = appState,
            group = reviewGroup,
            member = reviewMember,
            busy = busy,
            title = stringResource(if (promoting) R.string.make_admin else R.string.remove_admin),
            confirmLabel = stringResource(if (promoting) R.string.make_admin else R.string.remove_admin),
            description = if (promoting) null else stringResource(R.string.group_action_revoke_explanation),
            onConfirm = { onConfirmRoleChange(roleChange) },
            onDismiss = onDismissRoleChange,
        )
    }
    if (confirmRemove) {
        ProfileSheetModerationConfirmDialog(
            appState = appState,
            group = reviewGroup,
            member = reviewMember,
            busy = busy,
            title = stringResource(R.string.remove_from_group),
            confirmLabel = stringResource(R.string.remove_from_group),
            onConfirm = onConfirmRemove,
            onDismiss = onDismissRemove,
            destructive = true,
        )
    }
}

/** Reviews the public member and destination before the existing scoped mutation runs. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun ProfileSheetModerationConfirmDialog(
    appState: WhiteNoiseAppState,
    group: MemberReviewGroup,
    member: RecipientSearch.Candidate,
    busy: Boolean,
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    description: String? = null,
) {
    GroupMembersReviewDialog(
        appState = appState,
        groups = listOf(group),
        members = listOf(member),
        busy = busy,
        title = title,
        description = description,
        invitation = false,
        dismissEnabled = true,
        showProgress = false,
        confirmLabel = confirmLabel,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = destructive,
    )
}
