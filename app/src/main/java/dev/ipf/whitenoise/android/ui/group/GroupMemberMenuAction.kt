package dev.ipf.whitenoise.android.ui.group

internal enum class GroupMemberMenuAction {
    GrantAdmin,
    RevokeAdmin,
    RemoveMember,
    StepDownAsAdmin,
}

internal fun groupMemberMenuActions(
    viewerIsMember: Boolean,
    viewerIsAdmin: Boolean,
    targetIsSelf: Boolean,
    targetIsAdmin: Boolean,
): List<GroupMemberMenuAction> =
    when {
        !viewerIsMember || !viewerIsAdmin -> emptyList()
        targetIsSelf -> if (targetIsAdmin) listOf(GroupMemberMenuAction.StepDownAsAdmin) else emptyList()
        targetIsAdmin -> listOf(GroupMemberMenuAction.RevokeAdmin, GroupMemberMenuAction.RemoveMember)
        else -> listOf(GroupMemberMenuAction.GrantAdmin, GroupMemberMenuAction.RemoveMember)
    }
