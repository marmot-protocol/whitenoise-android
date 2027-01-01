package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

// The device credential step of Sign out & wipe (#6380): it comes last, after the typed keyword, and admits the wipe.

/**
 * Returns the start of a confirmed wipe of `requested` in runtime `epoch` (#6380), behind a device credential
 * prompt titled for this wipe. The prompt fails closed when cancelled, refused or unavailable.
 */
@Composable
internal fun rememberAccountWipeStart(appState: WhiteNoiseAppState): (String, Int) -> Unit {
    val challenge =
        rememberDeviceCredentialChallenge(R.string.sign_out_and_wipe_auth_title) {
            appState.present(R.string.toast_app_lock_screen_lock_required)
        }
    return { requested, epoch -> appState.startAccountWipeAfterCredential(challenge, requested, epoch) }
}

/**
 * Starts the confirmed wipe of [requested] once [challenge] accepts the device credential while App Lock is on, or
 * at once with App Lock off. External signer accounts are asked too, since the wipe deletes their messages as well.
 * Admission is checked after the credential, so a wipe, erase or sign-out that began during the prompt wins.
 */
internal fun WhiteNoiseAppState.startAccountWipeAfterCredential(
    challenge: RawKeyExportAuthentication,
    requested: String,
    epoch: Int,
) = requestAfterDeviceCredential(wipeNeedsAuthentication, challenge) {
    if (canStartDestructiveWipe) launchAccountWipe(this, requested, epoch)
}
