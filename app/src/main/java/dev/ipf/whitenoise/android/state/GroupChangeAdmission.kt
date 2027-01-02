package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Why MDK refused a group change in a way the user may override for one attempt (#3289). */
internal enum class GroupChangeCaution {
    /** The group may have moved past this device; a change from a stale epoch could split it for everyone. */
    CatchingUp,

    /** The group's last change has not reached every group relay, so members on those relays may not follow. */
    Undelivered,
}

/** Marks the retry that follows recorded acknowledgements and binds it to their runtime. */
internal class AdmittedGroupChange(
    val runtime: MarmotInterface?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AdmittedGroupChange>
}

/** The caution MDK's refusal carries, or null when this is not an overridable group-change refusal. */
internal fun Throwable.groupChangeCaution(): GroupChangeCaution? =
    when (this) {
        is MarmotKitException.GroupCatchingUp -> GroupChangeCaution.CatchingUp
        is MarmotKitException.GroupCommitUndelivered -> GroupChangeCaution.Undelivered
        else -> null
    }

/**
 * The user chose to wait instead of overriding [refusal], or, when [withdrawn], never got to decide because the change
 * stopped applying first. It is a cancellation, so a change that has done nothing yet stays quiet, and failure
 * presentation ignores it too. A flow whose earlier step already committed reports [refusal] instead, so its partial
 * state is never hidden.
 */
internal class GroupChangeDeclinedException(
    val refusal: MarmotKitException,
    val withdrawn: Boolean = false,
) : CancellationException("the group change waits for the group")

/**
 * The change a question is about: [accountRef]'s group [groupIdHex] in runtime [runtimeGeneration], named [title]
 * when the chat list knows it. A question belongs to that account and runtime only. [commitRefused] says a relay
 * refused an earlier confirmed change for good, so waiting cannot resolve the undelivered caution. [colorSeed] gives
 * the chat's initials the color of its chat row.
 */
internal data class GroupChangeTarget(
    val accountRef: String,
    val groupIdHex: String,
    val runtimeGeneration: Int,
    val title: String?,
    @StringRes val actionLabel: Int? = null,
    val affectedMemberIds: List<String> = emptyList(),
    val initialAdminIds: Set<String> = emptySet(),
    val retentionSeconds: ULong? = null,
    val commitRefused: Boolean = false,
    val colorSeed: String = groupIdHex,
    val switchGeneration: Long? = null,
)

/** One question to the user: wait, or let this one group change to [target] through despite [caution]. */
internal class GroupChangeConfirmation(
    val caution: GroupChangeCaution,
    val invite: Boolean,
    val target: GroupChangeTarget,
    private val decision: CompletableDeferred<Boolean>,
) {
    private var resolution: GroupChangeAnswer? = null

    /** Whether the user has chosen to wait, true from the tap on and before the asking coroutine has resumed. */
    val waitChosen: Boolean get() = synchronized(this) { resolution == GroupChangeAnswer.Wait }

    /** Records the user's answer; only the first answer counts. */
    fun answer(proceed: Boolean) {
        val next = if (proceed) GroupChangeAnswer.Continue else GroupChangeAnswer.Wait
        val won =
            synchronized(this) {
                if (resolution == null) {
                    resolution = next
                    true
                } else {
                    false
                }
            }
        if (won) decision.complete(proceed)
    }

    /** Withdraws the question without counting as a user Wait so callers end or re-ask cleanly. */
    fun withdraw() {
        val won =
            synchronized(this) {
                if (resolution == null) {
                    resolution = GroupChangeAnswer.Withdrawn
                    true
                } else {
                    false
                }
            }
        if (won) decision.complete(false)
    }

    /** Returns the recorded resolution once [decision] has completed. */
    internal fun resolvedAnswer(proceed: Boolean): GroupChangeAnswer =
        synchronized(this) {
            resolution ?: if (proceed) GroupChangeAnswer.Continue else GroupChangeAnswer.Wait
        }
}

/**
 * Asks the user, one question at a time, whether to override MDK's advisory refusals of a group change. The question
 * is shown at app level, so it survives the screen that started the change closing; cancelling the change withdraws
 * its question.
 */
internal class GroupChangeConfirmations {
    private val questions = Mutex()

    /** The question on screen, or null. */
    var pending: GroupChangeConfirmation? by mutableStateOf(null)
        private set

    /** Shows one question about [target] and returns whether the user chose to continue. */
    suspend fun ask(
        caution: GroupChangeCaution,
        invite: Boolean,
        target: GroupChangeTarget,
    ): Boolean = askAll(listOf(caution), invite, target)

    /**
     * Shows each of [cautions] about [target] in turn, with no other change's question between them, and returns
     * whether the user continued past all of them. The first Wait ends the session.
     */
    suspend fun askAll(
        cautions: List<GroupChangeCaution>,
        invite: Boolean,
        target: GroupChangeTarget,
    ): Boolean = askAllAnswers(cautions, invite, target) == GroupChangeAnswer.Continue

    /**
     * Shows each of [cautions] in turn while [wanted] holds, and distinguishes a user Wait from a withdrawal. A Wait
     * that was chosen in time stands, even if [wanted] ends before the asking coroutine has resumed with it.
     */
    internal suspend fun askAllWhileWanted(
        wanted: () -> Boolean,
        cautions: List<GroupChangeCaution>,
        invite: Boolean,
        target: GroupChangeTarget,
    ): GroupChangeAnswer {
        var shown: GroupChangeConfirmation? = null
        return askWhileWanted({ shown?.waitChosen == true || wanted() }) {
            askAllAnswers(cautions, invite, target, wanted) { shown = it }
        }
    }

    /** Shows each of [cautions] in turn, telling [onShown] about each question, until one is not continued past. */
    private suspend fun askAllAnswers(
        cautions: List<GroupChangeCaution>,
        invite: Boolean,
        target: GroupChangeTarget,
        wanted: () -> Boolean = { true },
        onShown: (GroupChangeConfirmation) -> Unit = {},
    ): GroupChangeAnswer =
        questions.withLock {
            for (caution in cautions) {
                if (!wanted()) return@withLock GroupChangeAnswer.Withdrawn
                val answer = show(caution, invite, target, onShown)
                if (answer != GroupChangeAnswer.Continue) return@withLock answer
            }
            GroupChangeAnswer.Continue
        }

    /** Puts one question on screen until it is answered, withdrawn, or its change is cancelled. */
    private suspend fun show(
        caution: GroupChangeCaution,
        invite: Boolean,
        target: GroupChangeTarget,
        onShown: (GroupChangeConfirmation) -> Unit,
    ): GroupChangeAnswer {
        val decision = CompletableDeferred<Boolean>()
        val question = GroupChangeConfirmation(caution, invite, target, decision)
        onShown(question)
        pending = question
        try {
            return question.resolvedAnswer(decision.await())
        } finally {
            if (pending === question) pending = null
        }
    }
}

/**
 * Runs one group [change] for [groupIdHex]. MDK refuses a change, advisorily, while the group may have moved past this
 * device or the group's last change has not reached every relay. For an interactive change, give MDK one chance
 * to close a gap before asking the user. If still refused, the user is asked whether to wait or continue, and
 * continuing acknowledges that refusal for one attempt and retries. [invite] selects the stronger wording MDK asks for
 * when inviting. See [admitGroupChange] for the retry rules.
 *
 * The change runs holding the group's commit lock, taken here unless the caller already holds it, so [change] must
 * not take it again. The lock is released while the user decides, because sends to the group take it too, and held
 * again before the acknowledgement, so no other change can spend that one-attempt acknowledgement before the retry.
 * MDK checks the retried change against the group as it is then.
 *
 * A [QueuedRosterCheck] lets the confirmed operation catch up in the background and waits for the owner before
 * asking. For other changes, when that account is not the active one, when
 * a switch away from it is under way, or when [askUser] is false for a change the user never asked for, nothing is
 * shown and the refusal is reported as an ordinary failure. The question is withdrawn as soon as its account,
 * runtime or [stillWanted] no longer holds, and all three are checked again just before acknowledging, so an answer
 * given after switching accounts, or after the change stopped applying, never acknowledges anything. A Wait chosen
 * before that stays the user's own answer.
 */
internal suspend fun <T> WhiteNoiseAppState.runGroupChange(
    accountRef: String,
    groupIdHex: String,
    invite: Boolean = false,
    askUser: Boolean = true,
    stillWanted: () -> Boolean = { true },
    @StringRes actionLabel: Int? = null,
    affectedMemberIds: List<String> = emptyList(),
    initialAdminIds: Set<String> = emptySet(),
    retentionSeconds: ULong? = null,
    recheckBeforeAcknowledgement: suspend () -> Boolean = { true },
    change: suspend () -> T,
): T {
    val generation = runtimeGeneration
    val queued = stillWanted as? QueuedRosterCheck
    val turn = if (queued == null) accountSwitchHandoff.capture() else null
    val runtime = marmotOrNull()
    val reviewedMembers = affectedMemberIds.map { resolveReviewedMemberRef(it) }
    val reviewedAdmins = initialAdminIds.map { resolveReviewedMemberRef(it) }.toSet()
    // The caller's check comes first: it may pause the change for a teardown that also ends the other conditions.
    val wanted = {
        stillWanted() &&
            marmotOrNull() === runtime &&
            (queued != null || (activeAccountRef == accountRef && runtimeGeneration == generation))
    }
    return withGroupCommitLockHeld(accountRef, groupIdHex) {
        admitGroupChange(
            catchUp = { refusal ->
                askUser && catchUpForChange(accountRef, groupIdHex, turn, refusal, wanted, recheckBeforeAcknowledgement)
            },
            ask = { cautions ->
                val refused = GroupChangeCaution.Undelivered in cautions && groupCommitRefused(accountRef, groupIdHex)
                val switchGeneration = accountSwitchHandoff.capture()
                val target =
                    GroupChangeTarget(
                        accountRef,
                        groupIdHex,
                        generation,
                        chatTitle(accountRef, groupIdHex),
                        actionLabel,
                        reviewedMembers,
                        reviewedAdmins,
                        retentionSeconds,
                        refused,
                        chatItem(accountRef, groupIdHex)?.avatarColorSeed ?: groupIdHex,
                        switchGeneration,
                    )
                askAboutChange(target, cautions, invite, askUser, wanted, queued)
            },
            acknowledge = { cautions ->
                recheckBeforeAcknowledgement() &&
                    acknowledgeGroupChange(cautions, runtime, wanted, accountRef, groupIdHex)
            },
            // MDK checks catching up first, so an owed commit's refusal hides behind it until the retry. A read that
            // fails counts as owed: asking once too often costs a question, asking too rarely leaves consent behind.
            hiddenBehind = { caution -> hiddenGroupChangeCautions(caution, accountRef, groupIdHex) },
            stillWanted = wanted,
            runtime = runtime,
            change = change,
        )
    }
}

/** Checks consent on IO, then sends all acknowledgements through the same runtime. */
private suspend fun WhiteNoiseAppState.acknowledgeGroupChange(
    cautions: List<GroupChangeCaution>,
    runtime: MarmotInterface?,
    wanted: () -> Boolean,
    accountRef: String,
    groupIdHex: String,
): Boolean =
    marmotIoIfAvailable {
        if (this !== runtime || !wanted()) return@marmotIoIfAvailable false
        for (caution in cautions) {
            when (caution) {
                GroupChangeCaution.CatchingUp -> acknowledgeGroupCatchingUp(accountRef, groupIdHex)
                GroupChangeCaution.Undelivered -> acknowledgeGroupCommitUndelivered(accountRef, groupIdHex)
            }
        }
        true
    } ?: false

/** Normalizes a reviewed group-change member reference to lowercase hex off Main when needed. */
private suspend fun WhiteNoiseAppState.resolveReviewedMemberRef(reference: String): String =
    if (isHexAccountId(reference)) {
        reference.trim().lowercase()
    } else {
        resolveNostrEntityAccountIdHex(reference) ?: reference
    }

/**
 * Runs [question] while [wanted] holds, rechecking it every [GROUP_CHANGE_RECHECK_MILLIS], and withdraws the question
 * as soon as it no longer does, so nobody answers for a change that stopped applying.
 */
private suspend fun askWhileWanted(
    wanted: () -> Boolean,
    question: suspend () -> GroupChangeAnswer,
): GroupChangeAnswer =
    coroutineScope {
        val answer = async { question() }
        while (!answer.isCompleted && wanted()) {
            withTimeoutOrNull(GROUP_CHANGE_RECHECK_MILLIS) { answer.join() }
        }
        if (answer.isCompleted) {
            answer.await()
        } else {
            answer.cancelAndJoin()
            GroupChangeAnswer.Withdrawn
        }
    }

internal const val GROUP_CHANGE_RECHECK_MILLIS = 250L

/** True while [target]'s account is still the active one in the runtime the question was asked in. */
internal fun WhiteNoiseAppState.ownsGroupChange(target: GroupChangeTarget): Boolean =
    activeAccountRef == target.accountRef && runtimeGeneration == target.runtimeGeneration

/** What became of one group-change question. */
internal enum class GroupChangeAnswer {
    /** The user accepted the risk for this one attempt. */
    Continue,

    /** The user chose to wait; nothing is acknowledged. */
    Wait,

    /** The change stopped applying before the user's answer could be used; nothing is acknowledged. */
    Withdrawn,

    /** The question cannot be asked, for another account or a change the user never asked for: an ordinary failure. */
    Unavailable,
}

/**
 * On a first catching-up refusal, [catchUp] can request one ordinary retry of [change] without consent.
 * After any remaining overridable refusal, [ask]s the user and, if they continue, [acknowledge]s that caution
 * and retries. A change can need both acknowledgements, and each is asked at most once per run, so the same refusal
 * again is rethrown as an ordinary failure. Waiting ends the change with a [GroupChangeDeclinedException] carrying
 * the refusal; a question that could not be asked rethrows the refusal; any other failure is rethrown unchanged.
 *
 * MDK keeps an acknowledgement until an attempt spends it, even when the other caution then refuses that attempt. So
 * every caution the retry will meet, including those [hiddenBehind] the reported one, is asked about in one session
 * before any is acknowledged, and read again once the user has answered, because answering takes time. The change
 * must still be [stillWanted] just before acknowledging. [acknowledge] may also return false if it cannot start on
 * the original runtime. Once acknowledgement starts, it and the retry run together despite caller cancellation.
 *
 * What the app cannot see is out of reach: MDK has no read-only catching-up check, so a group that starts catching up
 * while the user answers an undelivered question refuses the retry with the undelivered acknowledgement already kept.
 */
internal suspend fun <T> admitGroupChange(
    ask: suspend (List<GroupChangeCaution>) -> GroupChangeAnswer,
    acknowledge: suspend (List<GroupChangeCaution>) -> Boolean,
    hiddenBehind: suspend (GroupChangeCaution) -> List<GroupChangeCaution> = { emptyList() },
    stillWanted: () -> Boolean = { true },
    runtime: MarmotInterface? = null,
    catchUp: suspend (MarmotKitException.GroupCatchingUp) -> Boolean = { false },
    change: suspend () -> T,
): T {
    val asked = mutableSetOf<GroupChangeCaution>()
    var attempt: suspend () -> T = { attemptWithGroupCatchUp(change, catchUp) }
    while (true) {
        val refusal =
            try {
                return attempt()
            } catch (refused: MarmotKitException) {
                refused
            }
        val caution = refusal.groupChangeCaution()
        if (caution == null || !asked.add(caution)) throw refusal
        val consented = consentToEvery(listOf(caution), refusal, asked, ask, hiddenBehind)
        attempt = {
            withContext(NonCancellable) {
                if (!stillWanted() || !acknowledge(consented)) {
                    throw GroupChangeDeclinedException(refusal, withdrawn = true)
                }
                withContext(AdmittedGroupChange(runtime)) { change() }
            }
        }
    }
}

/**
 * Asks about [reported] and every caution hidden behind it, then reads again for any that appeared while the user was
 * answering, until nothing new turns up. Returns every caution the user continued past; ends the change otherwise.
 */
private suspend fun consentToEvery(
    reported: List<GroupChangeCaution>,
    refusal: MarmotKitException,
    asked: MutableSet<GroupChangeCaution>,
    ask: suspend (List<GroupChangeCaution>) -> GroupChangeAnswer,
    hiddenBehind: suspend (GroupChangeCaution) -> List<GroupChangeCaution>,
): List<GroupChangeCaution> {
    var consented = emptyList<GroupChangeCaution>()
    var needed = reported + reported.flatMap { hiddenBehind(it) }.filter { asked.add(it) }
    while (needed.isNotEmpty()) {
        ask(needed).requireContinue(refusal)
        consented = consented + needed
        needed = consented.flatMap { hiddenBehind(it) }.filter { asked.add(it) }
    }
    return consented
}

/** Lets the change go on after Continue, or ends it: as [refusal] when nobody could be asked, otherwise quietly. */
private fun GroupChangeAnswer.requireContinue(refusal: MarmotKitException) {
    when (this) {
        GroupChangeAnswer.Continue -> Unit
        GroupChangeAnswer.Wait, GroupChangeAnswer.Withdrawn ->
            throw GroupChangeDeclinedException(refusal, withdrawn = this == GroupChangeAnswer.Withdrawn)
        GroupChangeAnswer.Unavailable -> throw refusal
    }
}

/** A failed delivery read keeps the existing conservative confirmation behavior. */
private suspend fun WhiteNoiseAppState.hiddenGroupChangeCautions(
    caution: GroupChangeCaution,
    accountRef: String,
    groupIdHex: String,
): List<GroupChangeCaution> {
    val owed =
        caution == GroupChangeCaution.CatchingUp &&
            runCatchingCancellable { marmotIo { groupCommitDelivery(accountRef, groupIdHex) } }
                .fold(onSuccess = { it != null }, onFailure = { true })
    return if (owed) listOf(GroupChangeCaution.Undelivered) else emptyList()
}

/**
 * Whether a relay refused one of this account's confirmed changes to [groupIdHex] for good, which MDK reports until
 * the refusal is acknowledged. A failed read answers false, keeping the ordinary undelivered wording.
 */
private suspend fun WhiteNoiseAppState.groupCommitRefused(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    runCatchingCancellable { marmotIo { groupCommitDelivery(accountRef, groupIdHex) } }
        .getOrNull()
        ?.refusedRelays
        ?.isNotEmpty() == true
