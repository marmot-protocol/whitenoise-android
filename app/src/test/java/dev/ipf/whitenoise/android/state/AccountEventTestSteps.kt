package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Runs the steps of an account switch that touch member changes. One that does not land keeps the old account. */
internal fun WhiteNoiseAppState.switchTo(
    account: String,
    lands: Boolean = true,
) {
    val handoff = accountSession.handoff
    val request = handoff.beginRequest(account)
    clearPreviousAccountState()
    if (lands) switchMediaSessionForTest(account)
    handoff.finishRequest(request)
}

/** Things that take the account in view away and give it back, after which an earlier answer no longer counts. */
internal val PASSING_DEPARTURES: List<WhiteNoiseAppState.(account: String, other: String) -> Unit> =
    listOf(
        { account, other ->
            switchTo(other)
            switchTo(account)
        },
        { _, _ ->
            signOutInProgress = true
            accountSession.retireSelectionsForSignOut()
            signOutInProgress = false
        },
        { account, _ ->
            wipeInProgress = true
            wipeRuntimeState(restored = account)
            wipeInProgress = false
        },
    )

/** How a sign-out and a wipe show that they are running, which the app does before the teardown itself begins. */
internal val TEARDOWN_FLAGS: List<WhiteNoiseAppState.(running: Boolean) -> Unit> =
    listOf({ signOutInProgress = it }, { wipeInProgress = it })

/** Keeps [flag] set in [scope] until the result completes. */
internal fun WhiteNoiseAppState.holdTeardownFlag(
    scope: CoroutineScope,
    flag: WhiteNoiseAppState.(running: Boolean) -> Unit,
): CompletableDeferred<Unit> {
    val ended = CompletableDeferred<Unit>()
    flag(true)
    Snapshot.sendApplyNotifications()
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        ended.await()
        flag(false)
        Snapshot.sendApplyNotifications()
    }
    return ended
}

/** Leaves [account] saved and signed out, the way a finished sign-out does. */
internal fun WhiteNoiseAppState.finishSignOut(account: String) {
    clearPreviousAccountState()
    replaceAccounts(accounts.map { if (it.label == account) it.copy(signedOut = true) else it })
    forgetAccountRuntimeMirrors(account)
}

/** Removes [account], the way a finished wipe of the account in view does. */
internal fun WhiteNoiseAppState.finishWipe(account: String) {
    wipeRuntimeState()
    replaceAccounts(accounts.filterNot { it.label == account })
    forgetAccountRuntimeMirrors(account)
}

/** Advances the runtime generation as a wipe of the account in view does, putting [restored] back when it fails. */
internal fun WhiteNoiseAppState.wipeRuntimeState(restored: String? = null) {
    val step =
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
            .apply { isAccessible = true }
    val before = DestructiveAccountWipeRuntimeState(activeAccountRef, null, null, runtimeGeneration)
    val wiped = prepareDestructiveAccountWipeRuntimeState(before)
    step.invoke(this, wiped)
    if (restored != null) step.invoke(this, restoreFailedDestructiveAccountWipeRuntimeState(wiped, restored))
}

/** Puts [runtime] in place of the current one. */
internal fun WhiteNoiseAppState.replaceRuntime(runtime: AppMarmotRuntime) {
    WhiteNoiseAppState::class.java
        .getDeclaredField("marmotRuntime")
        .apply { isAccessible = true }
        .set(this, runtime)
}

/** Sets the account list as a finished sign-in, sign-out or wipe leaves it. */
internal fun WhiteNoiseAppState.replaceAccounts(accounts: List<AccountSummaryFfi>) {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setAccounts", List::class.java)
        .apply { isAccessible = true }
        .invoke(this, accounts)
}
