package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Whether a sign-out or wipe is running that may be [accountRef]'s. */
internal fun WhiteNoiseAppState.teardownRunning(accountRef: String): Boolean =
    signOutInProgress || wipeInProgress || accountSession.teardownSuppression.isSuppressed(accountRef)

/** Returns once no sign-out or wipe that may be [accountRef]'s is running. */
internal suspend fun WhiteNoiseAppState.awaitTeardownEnd(accountRef: String) {
    while (teardownRunning(accountRef)) {
        snapshotFlow { signOutInProgress || wipeInProgress }.first { !it }
        accountSession.teardownSuppression.awaitEnded(accountRef)
    }
}

/**
 * Runs [block] holding the group's commit lock. A sign-out or wipe that is still running may be another account's or
 * may fail, so this waits for it to end first; [block] then checks whether its change may still be sent. When one
 * begins before the change is sent, [block] throws [MemberChangePausedException] and runs again after it.
 */
internal suspend fun <T> WhiteNoiseAppState.withMemberChangeLock(
    accountRef: String,
    groupIdHex: String,
    block: suspend () -> T,
): T {
    var waitForOwner: (() -> Boolean)? = null
    while (true) {
        awaitTeardownEnd(accountRef)
        try {
            // Never hold the commit lock or make another native attempt while awaiting a fresh decision.
            while (!mayAskAboutMemberChange(accountRef) && waitForOwner?.invoke() == true) {
                delay(GROUP_CHANGE_RECHECK_MILLIS)
                awaitTeardownEnd(accountRef)
            }
            val ran =
                withGroupCommitLock(accountRef, groupIdHex) {
                    if (teardownRunning(accountRef)) {
                        null
                    } else {
                        waitForOwner = null
                        Result.success(block())
                    }
                }
            if (ran != null) return ran.getOrThrow()
        } catch (paused: MemberChangePausedException) {
            waitForOwner = paused.waitForOwner ?: waitForOwner
        }
    }
}
