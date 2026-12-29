package dev.ipf.whitenoise.android.state

/** Releases the group lock for the questions and discards answers from a superseded account turn. */
internal suspend fun WhiteNoiseAppState.askAboutChange(
    target: GroupChangeTarget,
    cautions: List<GroupChangeCaution>,
    invite: Boolean,
    askUser: Boolean,
    wanted: () -> Boolean,
): GroupChangeAnswer {
    val current = wanted()
    val switchGeneration = checkNotNull(target.switchGeneration)
    val sameTurn = { wanted() && accountSwitchHandoff.isCurrent(switchGeneration) }
    return when {
        !askUser || !mayAskAbout(target) -> GroupChangeAnswer.Unavailable
        !current -> GroupChangeAnswer.Withdrawn
        else -> {
            val answer =
                outsideGroupCommitLock(target.accountRef, target.groupIdHex) {
                    groupChangeConfirmations.askAllWhileWanted(sameTurn, cautions, invite, target)
                }
            if (answer == GroupChangeAnswer.Wait || sameTurn()) answer else GroupChangeAnswer.Withdrawn
        }
    }
}
