package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.GroupInviteResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R

/**
 * What MDK's acceptance of an invitation's roster change tells the inviter. None of these says the recipient has the
 * invitation or has joined: MDK sends each Welcome after the roster change, and reports that per recipient.
 */
internal enum class InviteAcceptance {
    /** A relay accepted the roster change; MDK sends the invitation itself next. */
    SENDING,

    /** MDK queued the roster change and publishes it later; nothing has been published yet. */
    QUEUED,

    /** MDK cannot say yet whether the roster change was published. */
    UNCONFIRMED,
}

internal fun SendAcceptDispositionFfi.inviteAcceptance(): InviteAcceptance =
    when (this) {
        SendAcceptDispositionFfi.PUBLISHED -> InviteAcceptance.SENDING
        SendAcceptDispositionFfi.ACCEPTED_PENDING -> InviteAcceptance.QUEUED
        SendAcceptDispositionFfi.COMPLETION_UNKNOWN -> InviteAcceptance.UNCONFIRMED
    }

/** An accepted invite always carries a summary; anything else is reported as unconfirmed, never as sending. */
internal fun GroupInviteResultFfi.inviteAcceptance(): InviteAcceptance {
    val disposition = invite.summary?.acceptDisposition
    return disposition?.inviteAcceptance() ?: InviteAcceptance.UNCONFIRMED
}

/** The notice for one invitation commit: one group, one or more people. */
@StringRes
internal fun InviteAcceptance.singleInviteTitle(): Int =
    when (this) {
        InviteAcceptance.SENDING -> R.string.toast_invitation_sending
        InviteAcceptance.QUEUED -> R.string.toast_invitation_queued
        InviteAcceptance.UNCONFIRMED -> R.string.toast_invitation_unconfirmed
    }

/** Sending is a confirmation; a queued or unconfirmed change is information the inviter may want to check later. */
internal fun InviteAcceptance.noticeKind(): TransientNoticeKind =
    if (this == InviteAcceptance.SENDING) TransientNoticeKind.Confirmation else TransientNoticeKind.Information

/**
 * Adds the commit's acceptance to a partial invite's skipped-people [detail]. A published commit adds nothing, so
 * the skipped names stay the whole detail; a queued or unconfirmed one keeps that distinction visible.
 */
internal fun InviteAcceptance.withSkippedDetail(detail: AppText): AppText =
    if (this == InviteAcceptance.SENDING) {
        detail
    } else {
        AppText.Resource(R.string.invite_result_detail_lines, listOf(detail, AppText.Resource(singleInviteTitle())))
    }

/**
 * The lines a multi-group result adds for groups whose change is not yet published, in a fixed order so a mixed
 * selection names each distinction once. Null when every accepted group is sending.
 */
internal fun List<InviteAcceptance>.weakerAcceptanceDetail(): AppText? {
    val lines =
        buildList {
            if (InviteAcceptance.QUEUED in this@weakerAcceptanceDetail) {
                add(AppText.Resource(R.string.invite_note_some_queued))
            }
            if (InviteAcceptance.UNCONFIRMED in this@weakerAcceptanceDetail) {
                add(AppText.Resource(R.string.invite_note_some_unconfirmed))
            }
        }
    return lines.reduceOrNull<AppText, AppText> { first, second ->
        AppText.Resource(R.string.invite_result_detail_lines, listOf(first, second))
    }
}

/** One notice in place of the generic one, for a caller such as re-sync whose invitation has its own meaning. */
internal data class InviteNotice(
    val title: AppText,
    val kind: TransientNoticeKind = TransientNoticeKind.Confirmation,
)

/**
 * How an invitation reports itself. [sendingNotice] replaces the published-commit notice and is read only once the
 * roster shows the commit; queued and unconfirmed commits keep their generic notices. [failureTitle] heads failures.
 */
internal data class InvitePresentation(
    val sendingNotice: (() -> InviteNotice)? = null,
    @param:StringRes val failureTitle: Int = R.string.toast_couldnt_add_members,
)
