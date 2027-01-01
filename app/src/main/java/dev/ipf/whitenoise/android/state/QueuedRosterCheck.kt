package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.delay

/**
 * Keeps a queued roster attempt tied to its original account until MDK needs consent. After that, losing the
 * answering visit restarts admission under [withMemberChangeLock], discarding every answer from that visit.
 */
internal class QueuedRosterCheck(
    private val kept: () -> Boolean,
) : () -> Boolean {
    private var needsOwner = false
    private var consentVisit: (() -> Boolean)? = null

    /** Recheck the original queue owner, including sign-out, before using even a previously accepted answer. */
    override fun invoke(): Boolean {
        val owned =
            try {
                kept()
            } catch (paused: MemberChangePausedException) {
                // A failed teardown must not retry a question for an account that is still hidden.
                if (needsOwner) throw MemberChangePausedException(kept)
                throw paused
            }
        if (owned && consentVisit?.invoke() == false) throw MemberChangePausedException(kept)
        return owned
    }

    /** A switch withdraws the question, not its change. Never repeat the native attempt just to re-open it. */
    suspend fun ask(
        state: WhiteNoiseAppState,
        target: GroupChangeTarget,
        cautions: List<GroupChangeCaution>,
        invite: Boolean,
        wanted: () -> Boolean,
    ): GroupChangeAnswer {
        needsOwner = true
        while (wanted()) {
            val question =
                target.copy(
                    runtimeGeneration = state.runtimeGeneration,
                    switchGeneration = state.accountSwitchHandoff.capture(),
                )
            val current = { wanted() && state.mayAskAbout(question) }
            if (current()) {
                val answer = state.groupChangeConfirmations.askAllWhileWanted(current, cautions, invite, question)
                val confirmed = answer == GroupChangeAnswer.Continue && current()
                if (confirmed) consentVisit = { state.mayAskAbout(question) }
                if (confirmed || answer == GroupChangeAnswer.Wait) {
                    return answer
                }
            } else {
                delay(GROUP_CHANGE_RECHECK_MILLIS)
            }
        }
        return GroupChangeAnswer.Withdrawn
    }
}
