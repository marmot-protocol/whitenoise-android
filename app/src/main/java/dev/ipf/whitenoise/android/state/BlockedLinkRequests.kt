package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi

/**
 * The sign-in MDK refused this request for, because the user said it was not theirs or removed the device. Null for
 * every other request, and empty when MDK does not name the sign-in.
 */
internal fun DeviceLinkPromptFfi.blockedSlot(): String? {
    val rejected = (state as? DeviceLinkPromptStateFfi.Ended)?.reason == DeviceLinkEndReasonFfi.REJECTED
    return if (rejected) slotIdHex.orEmpty() else null
}

/** What this device remembers about sign-ins whose link requests are blocked, by account reference and slot. */
internal interface BlockedLinkNotices {
    /** Whether the user dismissed the notice for [slotIdHex], which also covers its later requests. */
    fun isDismissed(
        accountRef: String,
        slotIdHex: String,
    ): Boolean

    /** Remembers that the user dismissed the notice for [slotIdHex]. */
    fun dismiss(
        accountRef: String,
        slotIdHex: String,
    )
}

/** Keeps dismissed notices with the account's other sign-in choices, so they leave the device with the account. */
internal class AppBlockedLinkNotices(
    private val appState: WhiteNoiseAppState,
) : BlockedLinkNotices {
    override fun isDismissed(
        accountRef: String,
        slotIdHex: String,
    ): Boolean {
        val accountIdHex = appState.accountIdHexOf(accountRef) ?: return false
        return slotIdHex in appState.signInAlerts.record(accountIdHex).dismissedBlocks
    }

    override fun dismiss(
        accountRef: String,
        slotIdHex: String,
    ) {
        val accountIdHex = appState.accountIdHexOf(accountRef) ?: return
        appState.signInAlerts.update(accountIdHex) { it.copy(dismissedBlocks = it.dismissedBlocks + slotIdHex) }
    }
}

/** Keeps when a sign-in the user just called not theirs appeared, because MDK no longer lists it afterwards. */
internal fun WhiteNoiseAppState.rememberRejectedSignIn(
    accountRef: String,
    slotIdHex: String,
    appearedAtSeconds: Long,
) {
    val accountIdHex = accountIdHexOf(accountRef) ?: return
    signInAlerts.update(accountIdHex) { it.copy(rejected = it.rejected + (slotIdHex to appearedAtSeconds)) }
}

/** When the sign-in behind a blocked request appeared, in Unix seconds, or null when this device never knew. */
internal fun WhiteNoiseAppState.blockedSignInAppearedAt(request: DeviceLinkRequest): Long? {
    val accountIdHex = accountIdHexOf(request.accountRef)
    val remembered = accountIdHex?.let { signInAlerts.record(it).rejected[request.blockedSlot] }
    return remembered ?: signInAlerts.snapshot(request.accountRef)?.signIns.appearedAt(request.blockedSlot)
}

/** When the listed sign-in in [slotIdHex] appeared, in Unix seconds, or null when it isn't listed or has no date. */
internal fun List<UnrecognizedSignInFfi>?.appearedAt(slotIdHex: String?): Long? {
    val listed = orEmpty().firstOrNull { it.slotIdHex == slotIdHex }
    return listed?.appearedAt?.toLong()?.takeIf { it > 0 }
}

/** The public key of the signed-in account [accountRef] names. */
private fun WhiteNoiseAppState.accountIdHexOf(accountRef: String): String? {
    val account = accounts.firstOrNull { it.label == accountRef }
    return account?.accountIdHex
}
