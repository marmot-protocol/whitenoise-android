package dev.ipf.whitenoise.android.state

import android.icu.text.ListFormatter
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException

/** The boundary a member change confirmed now for [accountRef] must hold until it is sent. */
internal fun WhiteNoiseAppState.captureMemberChanges(accountRef: String): Long {
    val lifetimes = accountSession.memberChangeLifetimes
    return lifetimes.capture(accountRef)
}

/**
 * Whether a member change confirmed at [captured] still belongs to [accountRef], by the rule waiting relay and follow
 * changes use: its [runtime] is current and its account was neither signed out nor wiped since. The account need not
 * be active.
 */
internal fun WhiteNoiseAppState.keepsMemberChange(
    accountRef: String,
    captured: Long,
    runtime: MarmotInterface?,
): Boolean = marmotOrNull() === runtime && accountSession.memberChangeLifetimes.isCurrent(accountRef, captured)

/** Whether a change its account still [keepsMemberChange] may be sent now, with no teardown of that account running. */
internal fun WhiteNoiseAppState.mayStillChangeMembers(
    accountRef: String,
    captured: Long,
    runtime: MarmotInterface?,
): Boolean {
    val tearingDown = accountSession.teardownSuppression.isSuppressed(accountRef)
    return !tearingDown && keepsMemberChange(accountRef, captured, runtime)
}

/**
 * The check just before a change is sent. False drops the change. A teardown of its account that has begun but may
 * still fail throws [MemberChangePausedException] instead, so [withMemberChangeLock] tries again when that has ended.
 */
internal fun WhiteNoiseAppState.mayStartMemberChange(
    accountRef: String,
    captured: Long,
    runtime: MarmotInterface?,
): Boolean =
    keepsMemberChange(accountRef, captured, runtime) &&
        (!teardownRunning(accountRef) || throw MemberChangePausedException())

/** Ends an attempt under [withMemberChangeLock] that has sent nothing, so that it runs again from the start. */
internal class MemberChangePausedException(
    /** After a lost consent visit, wait only while this account still owns the change. */
    val waitForOwner: (() -> Boolean)? = null,
) : CancellationException("the member change is waiting for its account")

/** Drops every member change still waiting for [accountRef], whose sign-out or wipe has just completed. */
internal fun WhiteNoiseAppState.endAccountMemberChanges(accountRef: String) {
    accountSession.memberChangeLifetimes.copyRemoved(accountRef) {}
    groupRosterChanges.clear(accountRef)
    profileGroupInvites.clear(accountRef)
    val activeOwned = toast?.takeIf { hiddenToastQueue.isOwnedBy(it, accountRef) }
    hiddenToastQueue.clearAccount(accountRef)
    activeOwned?.let(::clearToast)
}

/** Whether [accountRef] is in view and staying there, so the user may be asked about one of its member changes. */
internal fun WhiteNoiseAppState.mayAskAboutMemberChange(accountRef: String): Boolean {
    val tearingDown = signOutInProgress || wipeInProgress
    return !tearingDown && staysInView(accountRef)
}

/**
 * Returns the check for whether MDK's question about one attempt at a change of [accountRef] may stay open, and its
 * answer still be used. It is false once the account has left view. A sign-out or wipe closes the question but may
 * still fail, so while one runs the check throws [MemberChangePausedException]: the change waits for the end and is
 * asked about again. It throws too when the account is back in view after a switch, sign-out or wipe that came and
 * went between two checks, as an answer from before that is not used. The teardown comes before every other condition,
 * because a wipe clears the account in view before it can fail.
 */
internal fun WhiteNoiseAppState.memberChangeQuestionCheck(accountRef: String): () -> Boolean {
    val generation = runtimeGeneration
    val selection = accountSwitchHandoff.capture()
    return {
        val inView = staysInView(accountRef)
        val sameView = runtimeGeneration == generation && accountSwitchHandoff.isCurrent(selection)
        if (teardownRunning(accountRef) || (inView && !sameView)) throw MemberChangePausedException()
        inView
    }
}

/** Whether [accountRef] is in view with no switch taking it away, even while a sign-out or wipe is running. */
internal fun WhiteNoiseAppState.staysInView(accountRef: String): Boolean =
    activeAccountRef == accountRef && accountSwitchHandoff.captureForAccount(accountRef) != null

/** Whether [target]'s question may be shown or answered: its account is staying in view with no teardown running. */
internal fun WhiteNoiseAppState.mayAskAbout(target: GroupChangeTarget): Boolean =
    ownsGroupChange(target) &&
        !teardownRunning(target.accountRef) &&
        accountSwitchHandoff.captureForAccount(target.accountRef) != null &&
        (target.switchGeneration == null || accountSwitchHandoff.isCurrent(target.switchGeneration))

/**
 * Reports a member change that failed out of view, naming its account and [groupTitles]: neither is on screen. While a
 * sign-out or wipe runs the notice waits for it to end, and a change that is no longer [kept] by then needs none.
 */
internal fun WhiteNoiseAppState.reportHiddenMemberChangeFailure(
    accountRef: String,
    @StringRes title: Int,
    groupTitles: List<String>,
    kept: () -> Boolean,
) {
    val report = { if (kept()) presentHiddenMemberChangeFailure(accountRef, title, groupTitles) }
    if (teardownRunning(accountRef)) {
        launchMutation {
            awaitTeardownEnd(accountRef)
            report()
        }
    } else {
        report()
    }
}

private const val MAX_QUEUED_HIDDEN_TOASTS = 16

/**
 * Retains up to [MAX_QUEUED_HIDDEN_TOASTS] individual hidden member-change failure toasts in FIFO order and
 * summarizes any overflow per account and action title so every affected account and group is still reported.
 */
internal class HiddenToastQueue {
    private data class QueuedNotice(
        val accountRef: String,
        val notice: ToastMessage,
    )

    private data class OverflowKey(
        val accountRef: String,
        @StringRes val title: Int,
    )

    private data class OverflowBucket(
        val groups: LinkedHashSet<String>,
        val buildNotice: (List<String>) -> ToastMessage,
    )

    private val queued = ArrayDeque<QueuedNotice>()
    private val overflow = LinkedHashMap<OverflowKey, OverflowBucket>()
    private val ownerByNotice = java.util.IdentityHashMap<ToastMessage, String>()

    /** Advances when a queued hidden notice becomes active without touching [WhiteNoiseAppState.raisedToasts]. */
    var shownSequence by mutableIntStateOf(0)
        private set

    /** Marks [notice] as retained for [accountRef] after it becomes the active toast. */
    fun trackActive(
        accountRef: String,
        notice: ToastMessage,
    ) {
        ownerByNotice[notice] = accountRef
    }

    /** Queues [notice] for [accountRef] behind an active toast, preserving arrival order across overflow buckets. */
    fun enqueue(
        accountRef: String,
        @StringRes title: Int,
        groupTitles: List<String>,
        notice: ToastMessage,
        buildNotice: (List<String>) -> ToastMessage,
    ) {
        if (overflow.isEmpty() && queued.size < MAX_QUEUED_HIDDEN_TOASTS) {
            ownerByNotice[notice] = accountRef
            queued.addLast(QueuedNotice(accountRef, notice))
        } else {
            val key = OverflowKey(accountRef, title)
            val bucket = overflow.getOrPut(key) { OverflowBucket(LinkedHashSet(), buildNotice) }
            bucket.groups.addAll(groupTitles)
        }
    }

    /** Re-queues [displaced] at the front if it is an unseen retained notice overwritten by [incoming]. */
    fun onDisplaced(
        displaced: ToastMessage?,
        incoming: ToastMessage,
    ) {
        val owner = displaced?.let(ownerByNotice::get)
        if (displaced != null && owner != null && displaced !== incoming) {
            queued.addFirst(QueuedNotice(owner, displaced))
        }
    }

    /** Retires [cleared] and returns the next retained or overflow summary notice to present, if any. */
    fun onCleared(cleared: ToastMessage?): ToastMessage? {
        cleared?.let(ownerByNotice::remove)
        val nextQueued = queued.removeFirstOrNull()?.notice
        val next =
            nextQueued ?: overflow.entries.firstOrNull()?.let { (key, bucket) ->
                overflow.remove(key)
                bucket.buildNotice(bucket.groups.toList()).also { ownerByNotice[it] = key.accountRef }
            }
        if (next != null) shownSequence++
        return next
    }

    /** Whether [notice] is a retained hidden failure owned by [accountRef]. */
    fun isOwnedBy(
        notice: ToastMessage?,
        accountRef: String,
    ): Boolean = notice != null && ownerByNotice[notice] == accountRef

    /** Drops every queued, overflowed, and tracked hidden notice belonging to [accountRef]. */
    fun clearAccount(accountRef: String) {
        queued.removeAll { it.accountRef == accountRef }
        overflow.keys.removeAll { it.accountRef == accountRef }
        ownerByNotice.entries.removeAll { it.value == accountRef }
    }
}

/** Shows the notice for [groupTitles] of [accountRef], retaining it in the queue when another notice is active. */
private fun WhiteNoiseAppState.presentHiddenMemberChangeFailure(
    accountRef: String,
    @StringRes title: Int,
    groupTitles: List<String>,
) {
    val buildNotice: (List<String>) -> ToastMessage = { groups ->
        val account = accounts.firstOrNull { it.label == accountRef }
        val name = account?.let { accountDisplayNameCached(it.accountIdHex) } ?: accountRef
        val formatted = ListFormatter.getInstance(appContext.resources.configuration.locales[0]).format(groups)
        ToastMessage(
            title = AppText.Resource(title),
            detail = AppText.Resource(R.string.toast_member_change_check_group, listOf(formatted, name)),
        ).withSafeReport()
    }
    val notice = buildNotice(groupTitles)
    if (toast == null) {
        presentText(notice)
        toast?.let { hiddenToastQueue.trackActive(accountRef, it) }
    } else {
        hiddenToastQueue.enqueue(accountRef, title, groupTitles, notice, buildNotice)
    }
}
