package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupCatchUpOutcomeFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Releases the group lock for the questions and discards answers from a superseded account turn. */
internal suspend fun WhiteNoiseAppState.askAboutChange(
    target: GroupChangeTarget,
    cautions: List<GroupChangeCaution>,
    invite: Boolean,
    askUser: Boolean,
    wanted: () -> Boolean,
    queued: QueuedRosterCheck? = null,
): GroupChangeAnswer {
    if (!askUser) return GroupChangeAnswer.Unavailable
    if (queued != null) {
        return outsideGroupCommitLock(target.accountRef, target.groupIdHex) {
            queued.ask(this, target, cautions, invite, wanted)
        }
    }
    val current = wanted()
    val switchGeneration = checkNotNull(target.switchGeneration)
    val sameTurn = { wanted() && accountSwitchHandoff.isCurrent(switchGeneration) }
    return when {
        !mayAskAbout(target) -> GroupChangeAnswer.Unavailable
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

/** Retry once after recovery. The retry and any attempt after consent must never start another wait. */
internal suspend fun <T> attemptWithGroupCatchUp(
    change: suspend () -> T,
    catchUp: suspend (MarmotKitException.GroupCatchingUp) -> Boolean,
): T =
    try {
        change()
    } catch (gap: MarmotKitException.GroupCatchingUp) {
        if (!catchUp(gap)) throw gap
        change()
    }

/**
 * Let MDK recover only this group, using its default five-second budget. The wait releases the lock so sends
 * can proceed. A queued member change has no foreground [turn] until consent. The original owner and the
 * reviewed roster must still be valid under the lock before retrying. A failed fetch keeps the caution.
 */
internal suspend fun WhiteNoiseAppState.catchUpForChange(
    accountRef: String,
    groupIdHex: String,
    turn: Long?,
    refusal: MarmotKitException.GroupCatchingUp,
    wanted: () -> Boolean,
    recheck: suspend () -> Boolean,
): Boolean {
    if (teardownRunning(accountRef) || (turn != null && !staysInView(accountRef))) return false
    val current = {
        wanted() && stillOnCatchUpTurn(accountRef, turn)
    }
    val outcome =
        outsideGroupCommitLock(accountRef, groupIdHex) {
            runCatchingCancellable {
                if (marmotOrNull() == null) return@runCatchingCancellable null
                marmotTransfer {
                    if (current()) catchUpGroup(accountRef, groupIdHex, null) else GroupCatchUpOutcomeFfi.CANCELLED
                }
            }.getOrNull()
        }
    currentCoroutineContext().ensureActive()
    if (!current() || outcome == GroupCatchUpOutcomeFfi.CANCELLED) {
        throw GroupChangeDeclinedException(refusal, withdrawn = true)
    }
    val recovered = outcome == GroupCatchUpOutcomeFfi.CAUGHT_UP || outcome == GroupCatchUpOutcomeFfi.NOT_BEHIND
    if (recovered && (!recheck() || !current())) throw GroupChangeDeclinedException(refusal, withdrawn = true)
    return recovered
}

/** A queued change keeps its account through a switch. Teardown invalidates both kinds of change. */
private fun WhiteNoiseAppState.stillOnCatchUpTurn(
    accountRef: String,
    turn: Long?,
): Boolean {
    val sameTurn = turn == null || accountSwitchHandoff.captureForAccount(accountRef) == turn
    return sameTurn && !teardownRunning(accountRef)
}
