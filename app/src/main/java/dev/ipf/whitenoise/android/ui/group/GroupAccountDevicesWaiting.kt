package dev.ipf.whitenoise.android.ui.group

import android.icu.text.ListFormatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController

/** The linked-devices status names up to this many accounts and counts the rest (#4389). */
private const val MAX_NAMED_WAITING_ACCOUNTS = 3

/**
 * What the linked-devices status needs to name the accounts an admin is waiting on: whether the viewer is an admin,
 * the viewer's own account, which its own row already explains, and how to name and look up an account.
 */
internal class AccountDevicesWaitingNames(
    val isAdmin: Boolean,
    val myAccountIdHex: String?,
    val displayName: (String) -> String,
    val requestProfiles: (Iterable<String>) -> Unit,
)

/** Names accounts as the disband captions do: the viewer's nickname for them, otherwise their cached profile name. */
internal fun ConversationController.waitingNames(): AccountDevicesWaitingNames =
    AccountDevicesWaitingNames(
        isAdmin = isSelfAdmin,
        myAccountIdHex = conversationAccountIdHex,
        displayName = { id ->
            appState.contactNicknameFor(boundAccountRef, id) ?: appState.accountDisplayNameCached(id)
        },
        requestProfiles = appState::requestProfiles,
    )

/**
 * The accounts an admin is waiting on for the reason the status shows: those MDK names as holding activation back for
 * that same reason, in MDK's order, without the viewer's own. An account blocked for another reason is left out, so a
 * name is never put next to a reason that is not theirs. Empty for anyone who is not an admin (#4389).
 */
internal fun accountDevicesWaitingOn(
    readiness: AccountDevicesReadinessFfi,
    isAdmin: Boolean,
    myAccountIdHex: String?,
): List<String> {
    val shown = readiness.activation.accountBlock() ?: return emptyList()
    val blockers = groupAccountDeviceBlockers(readiness, isAdmin).filterValues { it == shown }.keys
    return blockers.filterNot { it.equals(myAccountIdHex, ignoreCase = true) }
}

/** The account blocker MDK's group-wide reason describes, or null for a reason no single account causes. */
private fun AccountDevicesActivationFfi.accountBlock(): AccountDevicesBlockFfi? =
    when (this) {
        AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE -> AccountDevicesBlockFfi.NEEDS_UPDATE
        AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT -> AccountDevicesBlockFfi.NEEDS_REPLACEMENT
        AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED -> AccountDevicesBlockFfi.DEVICE_LIMIT_EXCEEDED
        else -> null
    }

/**
 * "Waiting for Bob, Carol, Dave and 2 others." for the linked-devices status, or null when there is no one to name.
 * Names shown but not cached yet are requested, so they settle on a later frame. Accounts only counted are not.
 */
@Composable
internal fun accountDevicesWaitingSentence(
    readiness: AccountDevicesReadinessFfi,
    names: AccountDevicesWaitingNames,
): String? {
    val waitingOn =
        remember(readiness, names.isAdmin, names.myAccountIdHex) {
            accountDevicesWaitingOn(readiness, names.isAdmin, names.myAccountIdHex)
        }
    if (waitingOn.isEmpty()) return null
    val named = waitingOn.take(MAX_NAMED_WAITING_ACCOUNTS)
    LaunchedEffect(named) { names.requestProfiles(named) }
    val shown = named.map(names.displayName)
    val others = waitingOn.size - shown.size
    val items =
        if (others > 0) {
            shown + pluralStringResource(R.plurals.group_account_devices_waiting_others, others, others)
        } else {
            shown
        }
    val list = ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(items)
    return stringResource(R.string.group_account_devices_waiting_for, list)
}
