package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi

private const val ERASE_ALL_FINISHING_KEY = "erase_all_app_data_finishing"

/** One account's part in Erase all app data (#3661), named as it was before its wipe. */
internal data class ErasedAccount(
    val label: String,
    val name: String,
    /** Whether MDK no longer lists the account after the erase. */
    val erased: Boolean,
    /** The account's wipe report, or null when its wipe failed before it could report. */
    val report: WipeReport?,
) {
    /** Erased, but some relay or local cleanup stages did not finish, or its wipe ended without a report. */
    val cleanupUnfinished: Boolean get() = erased && report?.clean != true
}

/** What one Erase all app data run did to each account MDK listed when it started. */
internal data class EraseAllOutcome(
    val accounts: List<ErasedAccount>,
    /** MDK still lists an account after the run; null when that final read failed. */
    val accountsRemain: Boolean?,
) {
    val kept: List<ErasedAccount> get() = accounts.filterNot { it.erased }
    val cleanupUnfinished: List<ErasedAccount> get() = accounts.filter { it.cleanupUnfinished }

    /** Every account is gone, so only Android's own data is left to clear. */
    val everyAccountErased: Boolean get() = kept.isEmpty() && accountsRemain == false
}

/** App-root state of Erase all app data: whether it runs, and the outcome its sheet still has to show. */
internal class EraseAllAppDataState {
    var running by mutableStateOf(false)
    private var shownOutcome by mutableStateOf<EraseAllOutcome?>(null)

    /** The outcome the app-root sheet shows. Replacing or clearing it drops [retryUnlockFailure]. */
    var outcome: EraseAllOutcome?
        get() = shownOutcome
        set(value) {
            if (value !== shownOutcome) retryUnlockFailure = null
            shownOutcome = value
        }

    /**
     * Why the last Retry from the kept-accounts report did not unlock, shown in that report (#6219). It belongs to the
     * report, so it outlives App Lock hiding the sheet and a recreated activity, and goes when the report does.
     */
    var retryUnlockFailure by mutableStateOf<Int?>(null)
    var cleanupFinishUnconfirmed by mutableStateOf(false)
    var cleanupFinishAwaitingWindow by mutableStateOf(false)
    var deviceClearRequested = false
}

/** Result of the final Android-owned part of Erase all app data. */
internal enum class DeviceEraseResult {
    Requested,
    Refused,
    AwaitingWindow,
}

/**
 * Wipes every account MDK lists through the same native wipe as Sign Out & Wipe, which leaves each account's groups
 * and deletes its key packages from relays, and returns what happened to each. Returns null when the account list
 * cannot be read, so nothing was wiped. The active account goes last, so the session retires once and the app ends at
 * onboarding when every wipe succeeds. A failed wipe leaves that account signed in and listed, and the outcome says
 * so; whether an account is gone is read back from MDK after the run.
 */
internal suspend fun WhiteNoiseAppState.eraseEveryAccount(
    wipe: suspend (AccountSummaryFfi) -> AccountWipeCompletion? = { wipeAccountForErase(it) },
): EraseAllOutcome? =
    accountSession.teardownSuppression.suppressingAll {
        val listed = runCatchingCancellable { marmotIo { listAccounts() } }.getOrElse { return@suppressingAll null }
        val active = activeAccountRef
        val ordered = listed.sortedBy { it.label == active }
        val names = ordered.associate { it.label to accountDisplayNameCached(it.accountIdHex) }
        val completions =
            ordered.associate { account ->
                val completion =
                    try {
                        runCatchingCancellable { wipe(account) }.getOrNull()
                    } finally {
                        // Cleanup after the removal is published can still throw.
                        retireDeviceUnlinkedNotice(account.label)
                    }
                account.label to completion
            }
        val remaining = runCatchingCancellable { marmotIo { listAccounts() } }.getOrNull()?.map { it.label }?.toSet()
        EraseAllOutcome(
            accounts =
                ordered.map { account ->
                    val completion = completions[account.label]
                    val wipedLocally = completion?.native?.localCleanup?.completed == true
                    ErasedAccount(
                        label = account.label,
                        name = names.getValue(account.label),
                        erased = remaining?.let { account.label !in it } ?: wipedLocally,
                        report = completion?.report,
                    )
                },
            accountsRemain = remaining?.isNotEmpty(),
        )
    }

/** Wipes one account under the account lifetime, as a manual Sign Out & Wipe of that account does. */
private suspend fun WhiteNoiseAppState.wipeAccountForErase(account: AccountSummaryFfi): AccountWipeCompletion? {
    // A setup route for this account, or any route while the session retires, drains before the lifetime.
    if (account.label == activeAccountRef || accountSetup.controller?.account == account.label) accountSetup.close()
    return withAccountLifetime { signOutAndWipeActiveAccountLocked(account.label, account.accountIdHex) }
}

/**
 * Whether an erase run started and has not yet ended with an account kept, so a process that died once every account
 * was gone, before Android cleared the app's data, can resume on the next launch. Android's clear removes the
 * mark and cleanup report with everything else.
 */
internal val WhiteNoiseAppState.eraseAllFinishing: Boolean
    get() = preferences.getBoolean(ERASE_ALL_FINISHING_KEY, false)

/** Records that an erase is under way, so a process that dies after the last wipe finishes it on next launch. */
internal fun WhiteNoiseAppState.markEraseAllFinishing(): Boolean = preferences.commitEraseAllFinishingMark()

/**
 * Saves the finishing mark and returns whether it reached disk. Android updates the in-memory value before the disk
 * write, so a failed commit removes it again: otherwise a later write to the same file, such as Sign Out & Wipe on
 * the last account, would save the mark and the next launch would clear Android's data.
 */
internal fun SharedPreferences.commitEraseAllFinishingMark(): Boolean {
    if (edit().remove(PENDING_ERASE_CLEANUP_KEY).putBoolean(ERASE_ALL_FINISHING_KEY, true).commit()) return true
    edit().remove(ERASE_ALL_FINISHING_KEY).commit()
    return false
}

/**
 * Whether MDK still lists any account, read fresh for a finishing mark found at launch; null when the list cannot be
 * read. Onboarding also opens when only saved, signed-out accounts remain, and those must not lose Android's data.
 */
internal suspend fun WhiteNoiseAppState.accountsLeftAfterErase(): Boolean? {
    val accounts = runCatchingCancellable { marmotIo { listAccounts() } }.getOrNull() ?: return null
    return accounts.isNotEmpty()
}

/** Drops the recovery record once an account exists again, so a later launch never clears that account's data. */
internal fun WhiteNoiseAppState.forgetEraseAllFinishing() {
    preferences
        .edit()
        .remove(ERASE_ALL_FINISHING_KEY)
        .remove(PENDING_ERASE_CLEANUP_KEY)
        .commit()
}

/**
 * Keeps the finishing mark while waiting for a window or for Android to clear storage after accepting the request.
 * The existing finishing mark lets the next launch retry if the process dies before the clear. A refused clear
 * drops the mark because the user is directed to Android Settings to finish.
 */
internal suspend fun WhiteNoiseAppState.finishErasingDevice(clear: (suspend () -> DeviceEraseResult)? = null) =
    runCatchingCancellable {
        withAttachmentRemovalErasePaused { clear?.invoke() ?: clearAndroidAppData(appContext) }
    }.getOrDefault(DeviceEraseResult.Refused)
        .also { result ->
            if (result == DeviceEraseResult.Refused) forgetEraseAllFinishing()
        }
