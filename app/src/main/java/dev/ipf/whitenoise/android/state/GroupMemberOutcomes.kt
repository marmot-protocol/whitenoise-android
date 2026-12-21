package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.GroupCreationResultFfi
import dev.ipf.marmotkit.GroupInviteResultFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.whitenoise.android.R

/** Preserves typed single-recipient recovery for group creation and invites with no commit. */
internal fun groupMemberSelectionFailure(outcomes: List<MemberResolutionOutcomeFfi>): Throwable {
    val outcome = outcomes.singleOrNull() ?: return NoGroupMembersSelectedException(outcomes)
    return when (outcome.status) {
        MemberResolutionStatusFfi.MISSING_KEY_PACKAGE ->
            MarmotKitException.MissingKeyPackage(outcome.accountIdHex, MissingKeyPackageReasonFfi.NOT_FOUND)
        MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE ->
            MarmotKitException.MissingKeyPackage(outcome.accountIdHex, MissingKeyPackageReasonFfi.OBSOLETE_ONLY)
        MemberResolutionStatusFfi.MISSING_INBOX_ROUTE ->
            MarmotKitException.MissingMemberInboxRoute(outcome.accountIdHex)
        MemberResolutionStatusFfi.INCOMPLETE -> MarmotKitException.DirectoryLookupIncomplete(outcome.accountIdHex)
        MemberResolutionStatusFfi.INVALID_KEY_PACKAGE -> MarmotKitException.InvalidKeyPackageEvent("Invalid KeyPackage")
        MemberResolutionStatusFfi.INCOMPATIBLE_KEY_PACKAGE,
        MemberResolutionStatusFfi.SELECTED,
        -> NoGroupMembersSelectedException(outcomes)
    }
}

/** An absent group ID means the submitted nonempty selection produced no commit. */
internal fun GroupCreationResultFfi.requireCreatedGroupId(): String =
    groupIdHex
        ?: throw groupMemberSelectionFailure(memberOutcomes)

/** An absent invite summary means the selection produced no membership commit. */
internal fun GroupInviteResultFfi.requireAcceptedInvite(): GroupInviteResultFfi {
    if (invite.summary == null) throw groupMemberSelectionFailure(invite.memberOutcomes)
    return this
}

/** Names every skipped recipient, or returns null when any lacks a name, so a partial list never hides someone. */
internal fun List<MemberResolutionOutcomeFfi>.skippedGroupMemberNames(displayName: (String) -> String): List<String>? =
    skippedGroupMemberRefs()
        .map { displayName(it).trim() }
        .takeIf { names -> names.isNotEmpty() && names.none(String::isBlank) }

/**
 * Picks the named guidance for an all-skipped report. A reason every skipped recipient shares keeps its own remedy,
 * so an unfinished lookup still asks for a retry; a mix of reasons falls back to checking their chat setup.
 */
@StringRes
internal fun List<MemberResolutionOutcomeFfi>.allSkippedGuidance(): Int =
    filter { it.status != MemberResolutionStatusFfi.SELECTED }
        .map { outcome ->
            when (outcome.status) {
                MemberResolutionStatusFfi.INCOMPLETE -> R.string.error_no_group_members_selected_lookup_incomplete_for
                MemberResolutionStatusFfi.MISSING_INBOX_ROUTE -> R.string.error_no_group_members_selected_inbox_for
                MemberResolutionStatusFfi.INCOMPATIBLE_KEY_PACKAGE,
                MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE,
                -> R.string.error_no_group_members_selected_update_for
                MemberResolutionStatusFfi.MISSING_KEY_PACKAGE,
                MemberResolutionStatusFfi.INVALID_KEY_PACKAGE,
                MemberResolutionStatusFfi.SELECTED,
                -> R.string.error_no_group_members_selected_for
            }
        }.distinct()
        .singleOrNull() ?: R.string.error_no_group_members_selected_for

/** Formats skipped recipients using [appState] names for [accountRef], submitted labels, and off-main npubs. */
internal suspend fun List<MemberResolutionOutcomeFfi>.skippedGroupMembersDetailFor(
    appState: WhiteNoiseAppState,
    submittedLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    accountRef: String? = appState.activeAccountRef,
): AppText? = skippedInvitees().failedInviteesDetailFor(appState, map { it.accountIdHex }, submittedLabels, accountRef)

/**
 * Formats every skipped recipient beside their typed resolution reason for a partial-success notice, preserving the
 * count fallback whenever any skipped person has a blank display name and appending [shortKey] whenever multiple
 * submitted contacts share the same display name.
 */
internal fun List<MemberResolutionOutcomeFfi>.skippedGroupMembersDetail(
    shortKey: (String) -> String = { "" },
    displayName: (String) -> String,
): AppText? = skippedInvitees().failedInviteesDetail(map { it.accountIdHex }, shortKey, displayName)

/** The recipients MDK's resolution skipped, each with the concise reason a partial-success notice gives. */
internal fun List<MemberResolutionOutcomeFfi>.skippedInvitees(): List<FailedInvitee> =
    filter { it.status != MemberResolutionStatusFfi.SELECTED }
        .map { FailedInvitee(it.accountIdHex, it.status.partialSkipReasonRes()) }

/** Maps a skipped recipient's resolution status to a concise per-person reason for partial-batch notices. */
@StringRes
internal fun MemberResolutionStatusFfi.partialSkipReasonRes(): Int =
    when (this) {
        MemberResolutionStatusFfi.MISSING_INBOX_ROUTE -> R.string.group_member_skipped_no_inbox
        MemberResolutionStatusFfi.INCOMPLETE -> R.string.group_member_skipped_lookup_incomplete
        MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE,
        MemberResolutionStatusFfi.INCOMPATIBLE_KEY_PACKAGE,
        -> R.string.group_member_skipped_update_needed
        MemberResolutionStatusFfi.MISSING_KEY_PACKAGE,
        MemberResolutionStatusFfi.INVALID_KEY_PACKAGE,
        MemberResolutionStatusFfi.SELECTED,
        -> R.string.group_member_skipped_not_ready
    }

/** A missing name keeps the total visible, without implying that the named subset was the entire result. */
internal fun List<String>.missingGroupMembersDetail(displayName: (String) -> String): AppText? {
    if (isEmpty()) return null
    val names = map(displayName)
    return if (names.any(String::isBlank)) {
        AppText.Resource(R.string.group_members_not_added_count, listOf(size))
    } else {
        AppText.Plain(names.joinToString())
    }
}

/** Reads the shared runtime's eligibility result independently of its display names. */
private fun List<MemberResolutionOutcomeFfi>.skippedGroupMemberRefs(): List<String> =
    filter { it.status != MemberResolutionStatusFfi.SELECTED }.map(MemberResolutionOutcomeFfi::accountIdHex)
