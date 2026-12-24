package dev.ipf.whitenoise.android.state

import android.icu.text.ListFormatter
import androidx.annotation.StringRes
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.flow.first

/** The boundary a member change confirmed now for [accountRef] must hold until it is sent. */
internal fun WhiteNoiseAppState.captureMemberChanges(accountRef: String): Long {
    val lifetimes = accountSession.memberChangeLifetimes
    return lifetimes.capture(accountRef)
}

/**
 * Whether a member change confirmed at [captured] may still be sent, by the rule waiting relay and follow changes use:
 * its [runtime] is current and its account was neither signed out nor wiped since. The account need not be active.
 */
internal fun WhiteNoiseAppState.mayStillChangeMembers(
    accountRef: String,
    captured: Long,
    runtime: MarmotInterface?,
): Boolean =
    marmotOrNull() === runtime &&
        accountSession.memberChangeLifetimes.isCurrent(accountRef, captured) &&
        !accountSession.teardownSuppression.isSuppressed(accountRef)

/** Drops every member change still waiting for [accountRef], whose sign-out or wipe has just completed. */
internal fun WhiteNoiseAppState.endAccountMemberChanges(accountRef: String) {
    accountSession.memberChangeLifetimes.copyRemoved(accountRef) {}
    groupRosterChanges.clear(accountRef)
    profileGroupInvites.clear(accountRef)
}

/**
 * Runs [block] holding the group's commit lock. A sign-out or wipe that is still running may be another account's or
 * may fail, so this waits for it to end first; [block] then checks whether its change may still be sent.
 */
internal suspend fun <T> WhiteNoiseAppState.withMemberChangeLock(
    accountRef: String,
    groupIdHex: String,
    block: suspend () -> T,
): T {
    val tearingDown = { signOutInProgress || wipeInProgress }
    while (true) {
        if (tearingDown()) snapshotFlow(tearingDown).first { !it }
        val ran =
            withGroupCommitLock(accountRef, groupIdHex) { if (tearingDown()) null else Result.success(block()) }
        if (ran != null) return ran.getOrThrow()
    }
}

/** Whether [accountRef] is in view and staying there, so the user may be asked about one of its member changes. */
internal fun WhiteNoiseAppState.mayAskAboutMemberChange(accountRef: String): Boolean =
    activeAccountRef == accountRef &&
        accountSwitchHandoff.captureForAccount(accountRef) != null &&
        !signOutInProgress &&
        !wipeInProgress

/** Whether [target]'s question may be shown: its account is in view and no switch is taking it away. */
internal fun WhiteNoiseAppState.mayAskAbout(target: GroupChangeTarget): Boolean =
    ownsGroupChange(target) && accountSwitchHandoff.captureForAccount(target.accountRef) != null

/** Reports a member change that failed out of view, naming its account and [groupTitles]: neither is on screen. */
internal fun WhiteNoiseAppState.presentHiddenMemberChangeFailure(
    accountRef: String,
    @StringRes title: Int,
    groupTitles: List<String>,
) {
    val account = accounts.firstOrNull { it.label == accountRef }
    val name = account?.let { accountDisplayNameCached(it.accountIdHex) } ?: accountRef
    val groups = ListFormatter.getInstance(appContext.resources.configuration.locales[0]).format(groupTitles)
    present(title, AppText.Resource(R.string.toast_member_change_check_group, listOf(groups, name)))
}
