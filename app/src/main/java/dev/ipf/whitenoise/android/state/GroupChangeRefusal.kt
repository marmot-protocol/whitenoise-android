package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException

/** Why MDK turned down a change of a group's members or roles before it took anything. */
internal enum class GroupChangeRefusal {
    /** The group is still catching up, or an earlier change of it is still on its way. */
    GROUP_BUSY,

    /** Someone to invite has no usable keys or no inbox. */
    INVITEE_UNREACHABLE,

    /** This account, this group or this member does not allow the change. */
    NOT_ALLOWED,
}

/**
 * The refusal behind this failure, or null for one that says nothing about it. MDK checks all of these before its
 * commit, so nothing of a refused change is ever sent, whatever the group shows afterwards. After any other failure MDK
 * may hold the change without its reply having arrived. That includes failures that MDK can also raise while it reads
 * the group back after the commit, such as a busy account worker.
 */
internal fun Throwable.groupChangeRefusal(): GroupChangeRefusal? =
    when (this) {
        is MarmotKitException.GroupCatchingUp,
        is MarmotKitException.GroupCommitUndelivered,
        is MarmotKitException.GroupCommitPending,
        -> GroupChangeRefusal.GROUP_BUSY
        is MarmotKitException.MissingKeyPackage,
        is MarmotKitException.MissingMemberInboxRoute,
        is MarmotKitException.InvalidKeyPackageEvent,
        is MarmotKitException.DirectoryLookupIncomplete,
        -> GroupChangeRefusal.INVITEE_UNREACHABLE
        is MarmotKitException.NotGroupAdmin,
        is MarmotKitException.NotAdmin,
        is MarmotKitException.AlreadyAdmin,
        is MarmotKitException.MemberNotInGroup,
        is MarmotKitException.WouldRemoveLastAdmin,
        is MarmotKitException.AdminCannotSelfRemove,
        is MarmotKitException.GroupDisbanding,
        is MarmotKitException.GroupRemoved,
        is MarmotKitException.UnknownGroup,
        is MarmotKitException.UnknownAccount,
        is MarmotKitException.AccountUnlinked,
        -> GroupChangeRefusal.NOT_ALLOWED
        else -> null
    }
