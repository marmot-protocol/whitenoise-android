package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupCatchUpOutcomeFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Keeps a queued roster attempt tied to its original account until MDK needs consent. After that, losing the
 * answering visit restarts admission under [withMemberChangeLock], discarding every answer from that visit.
 */
internal class QueuedRosterCheck(
    private val kept: () -> Boolean,
) : () -> Boolean {
    private var consentVisit: (() -> Boolean)? = null

    /** Recheck the original queue owner, including sign-out, before using even a previously accepted answer. */
    override fun invoke(): Boolean {
        if (!kept()) return false
        if (consentVisit?.invoke() == false) throw MemberChangePausedException(kept)
        return true
    }

    /** A switch withdraws the question, not its change. Never repeat the native attempt just to re-open it. */
    suspend fun ask(
        state: WhiteNoiseAppState,
        target: GroupChangeTarget,
        cautions: List<GroupChangeCaution>,
        invite: Boolean,
        wanted: () -> Boolean,
    ): GroupChangeAnswer {
        while (wanted()) {
            val question =
                target.copy(
                    runtimeGeneration = state.runtimeGeneration,
                    switchGeneration = state.accountSwitchHandoff.capture(),
                )
            val current = { wanted() && state.mayAskAbout(question) }
            if (current()) {
                val answer = state.groupChangeConfirmations.askAllWhileWanted(current, cautions, invite, question)
                if (answer == GroupChangeAnswer.Wait) return answer
                if (answer == GroupChangeAnswer.Continue && current()) {
                    consentVisit = { state.mayAskAbout(question) }
                    return answer
                }
            } else {
                delay(GROUP_CHANGE_RECHECK_MILLIS)
            }
        }
        return GroupChangeAnswer.Withdrawn
    }
}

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
        wanted() && (turn == null || accountSwitchHandoff.captureForAccount(accountRef) == turn) && !teardownRunning(accountRef)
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
