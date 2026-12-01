package dev.ipf.whitenoise.android.state

/**
 * How inviting one profile to several groups went: of [attempted] groups, [failures] failed and in [waited] the user
 * chose to wait on a group-change question, so those groups were not invited either. [acceptances] holds MDK's
 * acceptance of each remaining group's invite commit, so a queued or unconfirmed commit is never reported as sending.
 */
internal data class ProfileGroupInviteOutcome(
    val attempted: Int,
    val failures: Int,
    val firstFailure: AppText? = null,
    val waited: Int = 0,
    val acceptances: List<InviteAcceptance> =
        List((attempted - failures - waited).coerceAtLeast(0)) { InviteAcceptance.SENDING },
) {
    val delivered: Int = attempted - failures - waited
    val completedSuccessfully: Boolean = attempted > 0 && failures == 0 && waited == 0
}
